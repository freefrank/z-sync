package com.z63.sync.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.util.Base64
import com.z63.sync.ble.LsSec.Companion.hex
import com.z63.sync.sync.LogBook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Nikon "connect to smart device" over Bluetooth LE, following SnapBridge's LSS protocol:
 * scan (service 0xDE00, manufacturer data with our client id and state flags), GATT with
 * notifications in SnapBridge's order, the 4-stage challenge through [LsSec] (which also yields
 * the session key), then the characteristics that matter here:
 * - CONNECTION_CONFIGURATION (encrypted SSID/passphrase, Bluetooth SPP size),
 * - CONNECTION_ESTABLISHMENT (0x01 turns the camera's Wi-Fi on, 0x02 asks for the SPP link),
 * - LSS_CONTROL_POINT (time / location / connection requests, answered read-modify-write).
 * Requires BLUETOOTH_SCAN/CONNECT.
 */
@SuppressLint("MissingPermission")
class NikonBle(private val ctx: Context) {

    data class Saved(
        val name: String,
        val bleAddress: String,
        val btcAddress: String,
        val serial: String,
        val model: String,
        val features: Int,
    ) {
        /** LSS_FEATURE bit 13: the camera dials in to the phone's RFCOMM server. */
        val btcCooperation get() = features and (1 shl 13) != 0
        val hasWifi get() = features and (1 shl 4) != 0
    }

    /** Manufacturer data of an advert: whose phone the camera is registered to, and its state. */
    data class Advert(val device: BluetoothDevice, val name: String?, val clientId: ByteArray?, val flags: Int, val rssi: Int) {
        val deepSleep get() = flags and 0x01 != 0
        val autoTransfer get() = flags and 0x02 != 0
        val quickWake get() = flags and 0x08 != 0
        val btcCoopWait get() = flags and 0x10 != 0
        /** Asleep or off with pictures for "upload while off": Bluetooth receive's turn, not Wi-Fi's. */
        val offWithPictures get() = offWithPictures(flags)

        companion object {
            /**
             * 0x10 is set on an idle camera too (0x1C awake, 0x1D asleep, both with an empty transfer
             * list), so only 0x02 means pictures are waiting; 0x01 says the camera is asleep or off.
             */
            fun offWithPictures(flags: Int) = flags and 0x03 == 0x03

            /**
             * A camera advertising 0x01 refuses GATT connections; one connect attempt wakes it and
             * it advertises without 0x01 30–75 s later. Only then is connecting worth it.
             */
            fun connectable(flags: Int) = flags and 0x01 == 0
        }
    }

    data class WifiCredentials(val ssid: String, val passphrase: String, val security: Int)
    data class ConnectionConfig(val wifi: WifiCredentials?, val sppMax: Int?)

    sealed interface State {
        data object Idle : State
        data class Busy(val msg: String) : State
        data class Paired(val saved: Saved) : State
        data class Failed(val msg: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val prefs = ctx.getSharedPreferences("ble2", Context.MODE_PRIVATE)
    private val adapter: BluetoothAdapter? get() = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    /**
     * One radio conversation at a time, BLE or Classic: each runs its LSS challenge from start to
     * finish under this lock.
     */
    val radioLock = Mutex()

    init {
        // 0.1/0.2 used a different identity scheme that never reached a session key.
        ctx.getSharedPreferences("ble", Context.MODE_PRIVATE).edit().clear().apply()
        saved()?.let { _state.value = State.Paired(it) }
    }

    // ------------------------------------------------------------------ identity

    /** 8 random bytes sent in every LSS challenge; the camera advertises the first 4 back. */
    val deviceId: ByteArray
        get() = prefs.getString("device_id", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: ByteArray(8).also {
                java.security.SecureRandom().nextBytes(it)
                prefs.edit().putString("device_id", Base64.encodeToString(it, Base64.NO_WRAP)).apply()
            }

    /** Name the camera shows for this phone, as SnapBridge builds it ("Android_" + model_NNNN, ≤ 32 bytes). */
    val clientName: String
        get() = prefs.getString("client_name", null) ?: run {
            val suffix = "_%04d".format(java.util.Random().nextInt(10000))
            val model = Build.MODEL.replace(Regex("[^\\x21-\\x7e]"), "_").take(31 - suffix.length)
            (model + suffix).also { prefs.edit().putString("client_name", it).apply() }
        }

    fun saved(): Saved? {
        val name = prefs.getString("name", null) ?: return null
        return Saved(
            name, prefs.getString("ble_addr", "")!!, prefs.getString("btc_addr", "")!!,
            prefs.getString("serial", "")!!, prefs.getString("model", "")!!, prefs.getInt("features", 0),
        )
    }

    private fun save(s: Saved) {
        prefs.edit().putString("name", s.name).putString("ble_addr", s.bleAddress).putString("btc_addr", s.btcAddress)
            .putString("serial", s.serial).putString("model", s.model).putInt("features", s.features).apply()
    }

    fun forget() {
        prefs.edit().remove("name").remove("ble_addr").remove("btc_addr").remove("serial").remove("model").remove("features").apply()
        _state.value = State.Idle
    }

    // ------------------------------------------------------------------ scanning

    private fun parseAdvert(r: ScanResult): Advert {
        var name: String? = r.scanRecord?.deviceName
        var clientId: ByteArray? = null
        var flags = 0
        val raw = r.scanRecord?.bytes
        if (raw != null) {
            var i = 0
            while (i < raw.size) {
                val len = raw[i].toInt() and 0xFF
                if (len == 0 || i + len >= raw.size + 0) break
                val type = raw[i + 1].toInt() and 0xFF
                if (type == 0xFF && len - 1 >= 7) {
                    clientId = raw.copyOfRange(i + 4, i + 8)
                    flags = raw[i + 8].toInt() and 0xFF
                }
                i += len + 1
            }
        }
        if (name == null) name = runCatching { r.device.name }.getOrNull()
        return Advert(r.device, name, clientId, flags, r.rssi)
    }

    private fun isOurs(a: Advert): Boolean = a.clientId != null && a.clientId.contentEquals(deviceId.copyOf(4))

    /** One advert matching [accept], or null after [timeoutMs]. */
    suspend fun scanOnce(timeoutMs: Long, lowPower: Boolean = false, accept: (Advert) -> Boolean): Advert? {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: throw java.io.IOException("蓝牙未开启")
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val a = parseAdvert(result)
                        if (accept(a) && cont.isActive) {
                            runCatching { scanner.stopScan(this) }
                            cont.resume(a)
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        LogBook.w("ble", "扫描失败 $errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                }
                scanner.startScan(filters, settings, cb)
                cont.invokeOnCancellation { runCatching { scanner.stopScan(cb) } }
            }
        }
    }

    /** The registered camera's advert (it carries our client id). */
    suspend fun findSaved(timeoutMs: Long, lowPower: Boolean = false): Advert? = scanOnce(timeoutMs, lowPower) { isOurs(it) }

    /**
     * Adverts of the registered camera from one long-running low-power scan. Android refuses more
     * than five scan starts in 30 s, so watchers keep a single scan open instead of polling.
     */
    fun savedAdverts(): Flow<Advert> = callbackFlow {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: throw java.io.IOException("蓝牙未开启")
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val a = parseAdvert(result)
                if (isOurs(a)) trySend(a)
            }

            override fun onScanFailed(errorCode: Int) {
                close(java.io.IOException("扫描失败 $errorCode"))
            }
        }
        scanner.startScan(filters, settings, cb)
        awaitClose { runCatching { scanner.stopScan(cb) } }
    }

    // ------------------------------------------------------------------ GATT

    /** An authenticated GATT link. Close it when done. */
    inner class Link internal constructor(
        private val gatt: BluetoothGatt,
        private val ops: Channel<Pair<Int, ByteArray?>>,
        val notifications: Channel<Pair<UUID, ByteArray>>,
        val disconnected: CompletableDeferred<Unit>,
    ) : AutoCloseable {
        lateinit var sec: LsSec; internal set
        var snapshot: LsSec.Snapshot? = null; internal set

        private fun chr(uuid: UUID, service: UUID = SERVICE): BluetoothGattCharacteristic? =
            gatt.getService(service)?.getCharacteristic(uuid)

        fun has(uuid: UUID) = chr(uuid) != null

        private suspend fun op(name: String, start: () -> Boolean): ByteArray? {
            if (disconnected.isCompleted) throw java.io.IOException("相机蓝牙已断开")
            while (ops.tryReceive().isSuccess) Unit
            delay(PACE_MS) // SnapBridge waits 500 ms before every read/write
            if (!start()) throw java.io.IOException("$name 无法发起")
            val (st, v) = withTimeoutOrNull(5000) { ops.receive() } ?: throw java.io.IOException("$name 超时")
            if (st != BluetoothGatt.GATT_SUCCESS) throw java.io.IOException("$name 失败 0x%X".format(st))
            return v
        }

        suspend fun read(uuid: UUID, service: UUID = SERVICE): ByteArray {
            val c = chr(uuid, service) ?: throw java.io.IOException("相机缺少特征 ${short(uuid)}")
            return op("读取 ${short(uuid)}") { gatt.readCharacteristic(c) } ?: ByteArray(0)
        }

        suspend fun write(uuid: UUID, value: ByteArray) {
            val c = chr(uuid) ?: throw java.io.IOException("相机缺少特征 ${short(uuid)}")
            op("写入 ${short(uuid)}") {
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    c.value = value
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(c)
                }
            }
        }

        internal suspend fun subscribe(uuid: UUID, indicate: Boolean, required: Boolean) {
            val c = chr(uuid) ?: if (required) throw java.io.IOException("相机缺少特征 ${short(uuid)}") else return
            gatt.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(CCCD) ?: return
            val v = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            repeat(50) { attempt ->
                while (ops.tryReceive().isSuccess) Unit
                val started = if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeDescriptor(d, v) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    d.value = v
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(d)
                }
                val st = if (started) withTimeoutOrNull(5000) { ops.receive() }?.first ?: -1 else -2
                if (st == BluetoothGatt.GATT_SUCCESS) return
                if (st != 0x81 || attempt == 49) throw java.io.IOException("订阅 ${short(uuid)} 失败 0x%X".format(st))
                delay(100)
            }
        }

        /** Next notification or indication on [uuid]; others stay queued for later readers. */
        suspend fun await(uuid: UUID, timeoutMs: Long): ByteArray? = withTimeoutOrNull(timeoutMs) {
            val skipped = ArrayList<Pair<UUID, ByteArray>>()
            try {
                for (p in notifications) {
                    if (p.first == uuid) return@withTimeoutOrNull p.second
                    skipped += p
                }
                null
            } finally {
                skipped.forEach { notifications.trySend(it) }
            }
        }

        // -------------------------------------------------------------- LSS characteristics

        suspend fun controlPoint(): Int = read(CONTROL_POINT).let { if (it.size >= 2) (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) else 0 }

        /** Clears one 4-bit request field (0 time, 4 location, 8 connection), keeping the others. */
        suspend fun clearRequest(shift: Int) {
            val v = controlPoint() and (0xF shl shift).inv()
            write(CONTROL_POINT, byteArrayOf(v.toByte(), (v ushr 8).toByte()))
        }

        suspend fun writeTime() = write(CURRENT_TIME, currentTime())

        /** Reads and decrypts CONNECTION_CONFIGURATION (SSID 32 B and passphrase 64 B, in that order). */
        suspend fun connectionConfig(): ConnectionConfig {
            val raw = read(CONNECTION_CONFIGURATION)
            if (raw.isEmpty()) throw java.io.IOException("连接配置为空")
            val flags = raw[0].toInt() and 0xFF
            LogBook.i("ble", "连接配置：标志 0x%02X 长度 ${raw.size}".format(flags))
            var off = 1
            var wifi: WifiCredentials? = null
            if (flags and 1 != 0 && raw.size >= 98) {
                snapshot?.let { sec.restore(it) }
                val ssid = sec.decipher(raw.copyOfRange(1, 33))
                val pass = sec.decipher(raw.copyOfRange(33, 97))
                wifi = WifiCredentials(cString(ssid), cString(pass), raw[97].toInt() and 0xFF)
                off = 98
            }
            var spp: Int? = null
            if (flags and 2 != 0 && raw.size >= off + 4) {
                spp = ByteBuffer.wrap(raw, off, 4).order(ByteOrder.LITTLE_ENDIAN).int
            }
            return ConnectionConfig(wifi, spp)
        }

        /** 0x01 = camera Wi-Fi on, 0x02 = Bluetooth Classic link, 0x80 = no connection needed. */
        suspend fun establish(value: Int) = write(CONNECTION_ESTABLISHMENT, byteArrayOf(value.toByte()))

        /** Answers pending time requests; returns the raw control point. */
        suspend fun serviceRequests(): Int {
            val cp = controlPoint()
            if (cp and 0xF != 0) {
                runCatching { writeTime(); clearRequest(0) }.onFailure { LogBook.w("ble", "同步时间失败", it) }
                LogBook.i("ble", "已按相机请求同步时间")
            }
            return cp
        }

        override fun close() {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    /**
     * Connects, enables notifications in SnapBridge's order and runs the LSS challenge.
     * A camera in deep sleep drops the first connection while it wakes, so connecting is retried.
     */
    suspend fun open(device: BluetoothDevice): Link {
        for (attempt in 1..CONNECT_TRIES) {
            try {
                return openOnce(device)
            } catch (e: GattUnavailable) {
                LogBook.w("ble", "蓝牙连接第 $attempt 次失败（${e.detail}）")
                // A camera that never answers is gone; only a quick refusal is worth another try.
                if (attempt == CONNECT_TRIES || e.timedOut) throw e
                delay(2_000)
            }
        }
        error("unreachable")
    }

    class NotAwake : java.io.IOException("相机没有从睡眠中醒来")

    /** The camera is off and has pictures for Bluetooth receive. */
    class OffWithPictures : java.io.IOException("相机已关机，照片经蓝牙接收")

    private class GattUnavailable(val detail: String, val timedOut: Boolean) : java.io.IOException("无法连接相机蓝牙服务")

    private suspend fun openOnce(device: BluetoothDevice): Link {
        var why = "超时"
        val ops = Channel<Pair<Int, ByteArray?>>(Channel.UNLIMITED)
        val notes = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        val ready = CompletableDeferred<Boolean>()
        val gone = CompletableDeferred<Unit>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!ready.isCompleted) why = if (status == GATT_CONNECTION_TIMEOUT) "超时，状态 $status" else "断开，状态 $status"
                    ready.complete(false)
                    gone.complete(Unit)
                    ops.trySend(-1 to null)
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) why = "读取服务失败，状态 $status"
                else if (g.getService(SERVICE) == null) why = "没有尼康服务"
                ready.complete(status == BluetoothGatt.GATT_SUCCESS && g.getService(SERVICE) != null)
            }

            @Deprecated("API < 33")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                notes.trySend(c.uuid to (c.value ?: ByteArray(0)))
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                notes.trySend(c.uuid to value)
            }

            @Deprecated("API < 33")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                ops.trySend(status to c.value)
            }

            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                ops.trySend(status to value)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                ops.trySend(status to null)
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                ops.trySend(status to null)
            }
        }
        val g = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        val ok = withTimeoutOrNull(30_000) { ready.await() } ?: false
        if (!ok) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
            throw GattUnavailable(why, timedOut = why.startsWith("超时"))
        }
        val link = Link(g, ops, notes, gone)
        try {
            link.subscribe(CONTROL_POINT, indicate = false, required = false)
            link.subscribe(CABLE_ATTACHMENT, indicate = false, required = false)
            link.subscribe(STATUS_FOR_CAPTURE, indicate = false, required = false)
            link.subscribe(AUTHENTICATION, indicate = true, required = true)
            link.subscribe(STATUS_FOR_CONTROL, indicate = true, required = false)
            link.subscribe(CONTROL_POINT_FOR_CONTROL, indicate = true, required = false)
            authenticate(link)
        } catch (t: Throwable) {
            link.close()
            throw t
        }
        return link
    }

    private suspend fun authenticate(link: Link) {
        val sec = LsSec()
        link.sec = sec
        val id = deviceId
        sec.init()
        val ourNonce = sec.stage1()
        link.write(AUTHENTICATION, byteArrayOf(1) + ourNonce + id)
        val s2 = link.await(AUTHENTICATION, 5000) ?: throw java.io.IOException("相机未回应认证（第 2 步）")
        if (s2.size < 17) throw java.io.IOException("认证第 2 步长度 ${s2.size}")
        val camNonce = s2.copyOfRange(1, 9)
        val camDev = s2.copyOfRange(9, 17)
        val mac = sec.stage3(camNonce, ourNonce, camDev)
            ?: throw java.io.IOException("相机认证码不符 (0x%X)，可能需要重新配对".format(sec.lastError))
        link.write(AUTHENTICATION, byteArrayOf(3) + ourNonce + mac)
        val s4 = link.await(AUTHENTICATION, 5000) ?: throw java.io.IOException("相机未回应认证（第 4 步）")
        if (s4.size < 17) throw java.io.IOException("认证第 4 步长度 ${s4.size}")
        if (!sec.generateKey(s4.copyOfRange(9, 17), id)) {
            throw java.io.IOException("生成会话密钥失败 (0x%X)".format(sec.lastError))
        }
        link.snapshot = sec.snapshot()
        LogBook.i("ble", "蓝牙认证完成（相机 id ${camDev.hex()}）")
    }

    // ------------------------------------------------------------------ flows

    /**
     * First-time pairing. The camera must be in Network menu → Connect to smart device → Pairing.
     * BLE challenge, our name, the camera's name/model/serial/features, then the Classic bond.
     */
    suspend fun pair() = radioLock.withLock {
        try {
            _state.value = State.Busy("正在搜索配对中的相机…")
            // Like SnapBridge's pairing scan: any LSS camera; the one in pairing mode answers the challenge.
            val ad = scanOnce(60_000) { true } ?: throw java.io.IOException("未发现处于配对状态的相机")
            LogBook.i("ble", "配对扫描：${ad.name} 标志 0x%02X 客户端 ${ad.clientId?.hex()}".format(ad.flags))
            _state.value = State.Busy("发现 ${ad.name ?: "相机"}，正在认证…")
            val saved = open(ad.device).use { link ->
                link.write(CLIENT_DEVICE_NAME, padded("Android_$clientName", 32))
                val camName = cString(link.read(SERVER_DEVICE_NAME)).ifBlank { ad.name ?: "Nikon" }
                runCatching { link.writeTime() }.onFailure { LogBook.w("ble", "写入时间失败", it) }
                val features = runCatching { le32(link.read(FEATURE)) }.getOrDefault(0)
                val model = runCatching { cString(link.read(MODEL_NUMBER, DIS)) }.getOrDefault("")
                val serial = runCatching { cString(link.read(SERIAL)) }.getOrDefault("")
                LogBook.i("ble", "配对相机 $camName 型号 $model 序列号 $serial 功能 0x%08X".format(features))
                Saved(camName, ad.device.address, "", serial, model, features)
            }
            save(saved)
            _state.value = State.Busy("请在手机弹出的蓝牙配对框中确认…")
            val btc = bondClassic(saved.name)
            val done = saved.copy(btcAddress = btc ?: "")
            save(done)
            _state.value = State.Paired(done)
        } catch (t: Throwable) {
            LogBook.e("ble", "蓝牙配对失败", t)
            _state.value = State.Failed(t.message ?: t.javaClass.simpleName)
            throw t
        }
    }

    /**
     * Classic bond with the camera's BR/EDR identity (found by name); returns its address. An old
     * bond (for example SnapBridge's) is removed first, as SnapBridge does: the camera re-keys on
     * every pairing, so a stale bond would make the RFCOMM link fail later.
     */
    private suspend fun bondClassic(camName: String): String? {
        val a = adapter ?: return null
        a.bondedDevices.filter { it.name == camName }.forEach { old ->
            LogBook.i("ble", "移除旧的经典蓝牙绑定 ${old.address}")
            runCatching { old.javaClass.getMethod("removeBond").invoke(old) }
            withTimeoutOrNull(10_000) { while (old.bondState != BluetoothDevice.BOND_NONE) delay(300) }
        }
        val found = CompletableDeferred<BluetoothDevice?>()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (d != null && d.type != BluetoothDevice.DEVICE_TYPE_LE && d.name == camName) found.complete(d)
            }
        }
        ctx.registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_FOUND))
        try {
            delay(800)
            a.startDiscovery()
            val dev = withTimeoutOrNull(120_000) { found.await() }
            a.cancelDiscovery()
            if (dev == null) {
                LogBook.w("ble", "未发现相机的经典蓝牙，关机传图需要它，请稍后重新配对")
                return null
            }
            dev.createBond()
            withTimeoutOrNull(120_000) {
                while (dev.bondState != BluetoothDevice.BOND_BONDED) delay(500)
            }
            LogBook.i("ble", "经典蓝牙绑定状态 ${dev.bondState}（${dev.address}）")
            return if (dev.bondState == BluetoothDevice.BOND_BONDED) dev.address else null
        } finally {
            runCatching { ctx.unregisterReceiver(rx) }
        }
    }

    /** Bonded Classic device of the saved camera (saved address, or by name). */
    fun classicDevice(): BluetoothDevice? {
        val s = saved() ?: return null
        val a = adapter ?: return null
        val bonded = a.bondedDevices
        return bonded.firstOrNull { it.address == s.btcAddress } ?: bonded.firstOrNull { it.name == s.name }?.also {
            save(s.copy(btcAddress = it.address))
        }
    }

    /**
     * A camera advertising deep sleep (0x01) refuses connections. One connect attempt wakes it;
     * then wait for an advert without 0x01. Quick wake (0x08) is set on every advert seen so far
     * and does not make a sleeping camera connectable.
     */
    suspend fun wakeIfNeeded(ad: Advert): Advert {
        if (Advert.connectable(ad.flags)) return ad
        LogBook.i("ble", "相机在睡眠（0x%02X），先唤醒".format(ad.flags))
        val touched = CompletableDeferred<Unit>()
        val g = ad.device.connectGatt(ctx, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                touched.complete(Unit)
            }
        }, BluetoothDevice.TRANSPORT_LE)
        withTimeoutOrNull(12_000) { touched.await() }
        runCatching { g.disconnect(); g.close() }
        val awake = scanOnce(WAKE_WAIT_MS, lowPower = false) { isOurs(it) && Advert.connectable(it.flags) }
            ?: throw NotAwake()
        LogBook.i("ble", "相机已醒（0x%02X）".format(awake.flags))
        return awake
    }

    /**
     * Asks the saved camera to turn its Wi-Fi access point on and returns the credentials
     * (decrypted with the session key). The camera has to be on or in standby nearby.
     */
    suspend fun openWifi(found: Advert, yieldIfOff: Boolean = false): WifiCredentials = radioLock.withLock {
        saved() ?: throw java.io.IOException("请先在设置里完成蓝牙配对")
        val ad = wakeIfNeeded(found)
        open(ad.device).use { link ->
            runCatching { link.write(CLIENT_DEVICE_NAME, padded("Android_$clientName", 32)) }
            val cp = link.serviceRequests()
            if ((cp ushr 8) and 0xF != 0) link.clearRequest(8)
            val power = runCatching { link.read(POWER_CONTROL).firstOrNull()?.toInt() ?: -1 }.getOrDefault(-1)
            // Power 3 was read from a camera in use, 2 from one just switched off. Off with pictures
            // waiting: Bluetooth receive goes first.
            if (yieldIfOff && ad.autoTransfer && power == 2) throw OffWithPictures()
            val cfg = link.connectionConfig()
            val wifi = cfg.wifi ?: throw java.io.IOException("相机未提供 Wi-Fi 配置（确认相机支持连接智能设备的 Wi-Fi）")
            link.establish(0x01)
            LogBook.i("ble", "已请求相机开启 Wi-Fi：${wifi.ssid}（加密 ${wifi.security}，电源 $power）")
            wifi
        }
    }

    companion object {
        private const val PACE_MS = 500L
        private const val CONNECT_TRIES = 3
        /** BluetoothGatt.GATT_CONNECTION_TIMEOUT (API 35). */
        private const val GATT_CONNECTION_TIMEOUT = 0x93
        private const val WAKE_WAIT_MS = 100_000L
        private const val BASE = "-3dd4-4255-8d62-6dc7b9bd5561"
        private fun nikon(short: String): UUID = UUID.fromString("0000$short$BASE")

        val SERVICE: UUID = nikon("de00")
        val AUTHENTICATION: UUID = nikon("2000")
        val POWER_CONTROL: UUID = nikon("2001")
        val CLIENT_DEVICE_NAME: UUID = nikon("2002")
        val SERVER_DEVICE_NAME: UUID = nikon("2003")
        val CONNECTION_CONFIGURATION: UUID = nikon("2004")
        val CONNECTION_ESTABLISHMENT: UUID = nikon("2005")
        val CURRENT_TIME: UUID = nikon("2006")
        val CONTROL_POINT: UUID = nikon("2008")
        val FEATURE: UUID = nikon("2009")
        val CABLE_ATTACHMENT: UUID = nikon("200a")
        val SERIAL: UUID = nikon("200b")
        val STATUS_FOR_CONTROL: UUID = nikon("2020")
        val CONTROL_POINT_FOR_CONTROL: UUID = nikon("2021")
        val STATUS_FOR_CAPTURE: UUID = nikon("2081")
        val DIS: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        val MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        /** Bluetooth Classic SPP, used for PTP over RFCOMM. */
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

        fun short(u: UUID) = u.toString().substring(4, 8)

        fun cString(b: ByteArray): String {
            val n = b.indexOf(0).let { if (it < 0) b.size else it }
            return String(b, 0, n, Charsets.UTF_8).trim()
        }

        fun padded(s: String, n: Int): ByteArray = s.toByteArray(Charsets.UTF_8).copyOf(n)

        fun le32(b: ByteArray): Int = if (b.size < 4) 0 else ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int

        /**
         * CURRENT_TIME, 10 bytes: u16 year, month, day, hour, minute, second (UTC wall clock, as
         * SnapBridge computes it), DST code (0 none, 2 +30 min, 4 +60, 8 +120), s8 zone hours,
         * u8 zone minutes (standard offset).
         */
        fun currentTime(now: Long = System.currentTimeMillis(), tz: TimeZone = TimeZone.getDefault()): ByteArray {
            val raw = tz.rawOffset
            val dst = tz.getOffset(now) - raw
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = now }
            val dstCode = when (dst / 60_000) { 0 -> 0; 30 -> 2; 60 -> 4; 120 -> 8; else -> 0xFF }
            return ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(c.get(Calendar.YEAR).toShort())
                .put((c.get(Calendar.MONTH) + 1).toByte())
                .put(c.get(Calendar.DAY_OF_MONTH).toByte())
                .put(c.get(Calendar.HOUR_OF_DAY).toByte())
                .put(c.get(Calendar.MINUTE).toByte())
                .put(c.get(Calendar.SECOND).toByte())
                .put(dstCode.toByte())
                .put((raw / 3_600_000).toByte())
                .put((Math.abs(raw / 60_000) % 60).toByte())
                .array()
        }
    }
}

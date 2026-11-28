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
import com.z63.sync.sync.LogBook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Nikon "connect to smart device" over Bluetooth LE: scan, 4-stage pairing, controller name,
 * Bluetooth Classic bond, and reconnect to a saved camera.
 *
 * Protocol source: furble / nsg (see [NikonBleAuth]). Requires BLUETOOTH_SCAN/CONNECT.
 */
@SuppressLint("MissingPermission")
class NikonBle(private val ctx: Context) {

    data class Saved(val name: String, val address: String, val device: Int, val nonce: Int, val serial: String)

    sealed interface State {
        data object Idle : State
        data class Busy(val msg: String) : State
        data class Paired(val saved: Saved) : State
        data class Failed(val msg: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val prefs = ctx.getSharedPreferences("ble", Context.MODE_PRIVATE)
    private val adapter: BluetoothAdapter? get() = ctx.getSystemService(BluetoothManager::class.java)?.adapter

    fun saved(): Saved? {
        val name = prefs.getString("name", null) ?: return null
        return Saved(
            name, prefs.getString("addr", "")!!, prefs.getInt("device", 0), prefs.getInt("nonce", 0),
            prefs.getString("serial", "")!!,
        )
    }

    private fun save(s: Saved) {
        prefs.edit().putString("name", s.name).putString("addr", s.address).putInt("device", s.device)
            .putInt("nonce", s.nonce).putString("serial", s.serial).apply()
    }

    fun forget() {
        prefs.edit().clear().apply()
        _state.value = State.Idle
    }

    init {
        saved()?.let { _state.value = State.Paired(it) }
    }

    // ------------------------------------------------------------------ scanning

    /** Scan for a camera in pairing mode (service UUID, no manufacturer data) or a saved one (0x0399). */
    private suspend fun scan(forPairing: Boolean, timeoutMs: Long, matchName: String? = null): ScanResult? {
        val scanner = adapter?.bluetoothLeScanner ?: throw IllegalStateException("蓝牙未开启")
        val filters = if (forPairing) {
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
        } else {
            listOf(ScanFilter.Builder().setManufacturerData(NIKON_COMPANY, byteArrayOf()).build())
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val manu = result.scanRecord?.getManufacturerSpecificData(NIKON_COMPANY)
                        val name = result.scanRecord?.deviceName ?: result.device.name
                        val ok = if (forPairing) manu == null else (matchName == null || name == matchName)
                        if (ok && cont.isActive) {
                            runCatching { scanner.stopScan(this) }
                            cont.resume(result)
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

    // ------------------------------------------------------------------ GATT plumbing

    private class Gatt(val gatt: BluetoothGatt, val events: Channel<Pair<UUID, ByteArray>>, val ops: Channel<Int>)

    private suspend fun connect(device: BluetoothDevice): Gatt {
        val events = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        val ops = Channel<Int>(Channel.UNLIMITED)
        val ready = CompletableDeferred<Boolean>()
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.requestMtu(185)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    ready.complete(false)
                    ops.trySend(-1)
                    events.close()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                g.discoverServices()
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                ready.complete(status == BluetoothGatt.GATT_SUCCESS && g.getService(SERVICE) != null)
            }

            @Deprecated("API < 33")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                events.trySend(c.uuid to (c.value ?: ByteArray(0)))
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                events.trySend(c.uuid to value)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                ops.trySend(status)
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                ops.trySend(status)
            }
        }
        val g = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        val ok = withTimeoutOrNull(15_000) { ready.await() } ?: false
        if (!ok) {
            g.close()
            throw java.io.IOException("无法连接相机蓝牙服务")
        }
        return Gatt(g, events, ops)
    }

    private fun chr(g: Gatt, uuid: UUID): BluetoothGattCharacteristic =
        g.gatt.getService(SERVICE)?.getCharacteristic(uuid) ?: throw java.io.IOException("相机缺少特征 $uuid")

    private suspend fun subscribe(g: Gatt, uuid: UUID, indicate: Boolean) {
        val c = chr(g, uuid)
        g.gatt.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD) ?: return
        val v = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            g.gatt.writeDescriptor(d, v)
        } else {
            @Suppress("DEPRECATION")
            d.value = v
            @Suppress("DEPRECATION")
            g.gatt.writeDescriptor(d)
        }
        val st = withTimeout(5000) { g.ops.receive() }
        if (st != BluetoothGatt.GATT_SUCCESS) throw java.io.IOException("订阅失败 $st")
    }

    private suspend fun write(g: Gatt, uuid: UUID, value: ByteArray) {
        val c = chr(g, uuid)
        if (Build.VERSION.SDK_INT >= 33) {
            g.gatt.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            c.value = value
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.gatt.writeCharacteristic(c)
        }
        val st = withTimeout(5000) { g.ops.receive() }
        if (st != BluetoothGatt.GATT_SUCCESS) throw java.io.IOException("写入失败 ${"0x%X".format(st)}")
    }

    private suspend fun awaitEvent(g: Gatt, uuid: UUID, timeoutMs: Long): ByteArray? = withTimeoutOrNull(timeoutMs) {
        for ((u, v) in g.events) if (u == uuid) return@withTimeoutOrNull v
        null
    }

    private suspend fun handshake(g: Gatt, ts: Long, device: Int, nonce: Int): String {
        subscribe(g, PAIR, indicate = true)
        runCatching { subscribe(g, NOT1, indicate = false) }
        val auth = NikonBleAuth(ts, device, nonce)
        write(g, PAIR, auth.stage1())
        val s2 = awaitEvent(g, PAIR, 10_000) ?: throw java.io.IOException("相机未回应配对（阶段 2）")
        val s3 = auth.onStage2(s2) ?: throw java.io.IOException("相机挑战校验失败")
        write(g, PAIR, s3)
        val s4 = awaitEvent(g, PAIR, 10_000) ?: throw java.io.IOException("相机未回应配对（阶段 4）")
        if (!auth.onStage4(s4)) throw java.io.IOException("相机确认校验失败")
        return auth.serial.orEmpty()
    }

    // ------------------------------------------------------------------ public flows

    /** Full first-time pairing. The camera must be in "connect to smart device → pairing". */
    suspend fun pair(controllerName: String) {
        try {
            _state.value = State.Busy("正在搜索配对中的相机…")
            val r = scan(forPairing = true, timeoutMs = 30_000) ?: throw java.io.IOException("未发现处于配对状态的相机")
            val camName = r.scanRecord?.deviceName ?: r.device.name ?: "Nikon"
            _state.value = State.Busy("发现 $camName，正在握手…")
            val (ts, device, nonce) = NikonBleAuth.newIdentity()
            val g = connect(r.device)
            val serial = try {
                val serial = handshake(g, ts, device, nonce)
                awaitEvent(g, NOT1, 3000)
                write(g, ID, controllerName.toByteArray(Charsets.US_ASCII))
                awaitEvent(g, NOT1, 3000)
                serial
            } finally {
                g.gatt.disconnect()
                g.gatt.close()
            }
            val saved = Saved(camName, r.device.address, device, nonce, serial)
            save(saved)
            LogBook.i("ble", "BLE 握手完成：$camName 序列号 $serial")
            _state.value = State.Busy("请在手机弹出的蓝牙配对框中确认相机上显示的数字…")
            bondClassic(camName)
            _state.value = State.Paired(saved)
        } catch (t: Throwable) {
            LogBook.e("ble", "蓝牙配对失败", t)
            _state.value = State.Failed(t.message ?: t.javaClass.simpleName)
            throw t
        }
    }

    /** After the BLE handshake the camera shows up as a separate Classic device to bond with. */
    private suspend fun bondClassic(camName: String) {
        val a = adapter ?: return
        if (a.bondedDevices.any { it.name == camName }) return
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
            val dev = withTimeoutOrNull(30_000) { found.await() }
            a.cancelDiscovery()
            if (dev == null) {
                LogBook.w("ble", "未发现相机的经典蓝牙地址，跳过绑定（位置信息等功能可能受限）")
                return
            }
            dev.createBond()
            withTimeoutOrNull(60_000) {
                while (dev.bondState != BluetoothDevice.BOND_BONDED) delay(500)
            }
            LogBook.i("ble", "经典蓝牙绑定状态 ${dev.bondState}")
        } finally {
            runCatching { ctx.unregisterReceiver(rx) }
        }
    }

    /**
     * Wake check for a saved camera: find it, connect, and redo the handshake with the saved
     * identity. Returns true when the camera is in range and accepted us.
     */
    suspend fun reconnect(timeoutMs: Long = 20_000): Boolean {
        val s = saved() ?: return false
        // Reconnect reuses the saved device/nonce; the timestamp is fresh each time.
        val ts = java.security.SecureRandom().nextLong()
        val r = scan(forPairing = false, timeoutMs = timeoutMs, matchName = s.name) ?: return false
        val g = connect(r.device)
        return try {
            handshake(g, ts, s.device, s.nonce)
            LogBook.i("ble", "已通过蓝牙连接 ${s.name}")
            true
        } catch (t: Throwable) {
            LogBook.w("ble", "蓝牙重连握手失败", t)
            false
        } finally {
            g.gatt.disconnect()
            g.gatt.close()
        }
    }

    companion object {
        private const val BASE = "-3dd4-4255-8d62-6dc7b9bd5561"
        val SERVICE: UUID = UUID.fromString("0000de00$BASE")
        val PAIR: UUID = UUID.fromString("00002000$BASE")
        val ID: UUID = UUID.fromString("00002002$BASE")
        val TIME: UUID = UUID.fromString("00002006$BASE")
        val NOT1: UUID = UUID.fromString("00002008$BASE")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val NIKON_COMPANY = 0x0399
    }
}

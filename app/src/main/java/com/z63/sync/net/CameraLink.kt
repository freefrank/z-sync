package com.z63.sync.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import com.z63.sync.ptp.Ptp
import com.z63.sync.sync.LogBook
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlin.coroutines.resume

/** A reachable camera: where to connect and which network to bind sockets to. */
data class CameraEndpoint(val host: String, val socketFactory: SocketFactory, val network: Network?, val via: String)

/**
 * Finds the camera on Wi-Fi.
 *
 * AP mode: the camera is the hotspot. Either the phone already joined it in system settings, or
 * the app requests it with [WifiNetworkSpecifier]. The network has no internet, so every socket is
 * bound to it explicitly and a NetworkRequest is held so Android does not drop it.
 *
 * STA mode: camera and phone share a router. The camera is found by a saved address, Bonjour
 * `_ptp._tcp`, or a subnet scan of port 15740.
 */
class CameraLink(private val ctx: Context) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private var heldCallback: ConnectivityManager.NetworkCallback? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun release() {
        heldCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        heldCallback = null
        multicastLock?.let { if (it.isHeld) it.release() }
        multicastLock = null
    }

    // ------------------------------------------------------------------ AP

    /**
     * Get the camera hotspot network. If [ssid] is set and the phone is not on it yet, ask the
     * system to join it (shows a one-tap system dialog). Returns null on timeout.
     */
    /** [security] as the camera reports it over BLE: 0 open, 1 WPA2, 2 WPA3, 3 WPA2/WPA3; -1 unknown (WPA2). */
    suspend fun acquireAp(ssid: String, password: String, timeoutMs: Long = 45_000, security: Int = -1): CameraEndpoint? {
        // Already on a Wi-Fi network whose gateway answers PTP/IP? Use it as is.
        findWifiWithCamera()?.let { return it }
        if (ssid.isBlank()) {
            // No SSID saved: wait for the user to join the camera hotspot in system settings.
            LogBook.i("link", "等待手机连接相机热点（系统 Wi-Fi 设置）")
            return withTimeoutOrNull(timeoutMs) {
                while (true) {
                    kotlinx.coroutines.delay(3000)
                    findWifiWithCamera()?.let { return@withTimeoutOrNull it }
                }
                @Suppress("UNREACHABLE_CODE") null
            }
        }
        release()
        val wpa3 = android.os.Build.VERSION.SDK_INT >= 30 &&
            ctx.getSystemService(android.net.wifi.WifiManager::class.java)?.isWpa3SaeSupported == true
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            when {
                password.isEmpty() || security == 0 -> Unit
                security == 2 || (security == 3 && wpa3) -> setWpa3Passphrase(password)
                else -> setWpa2Passphrase(password)
            }
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        LogBook.i("link", "请求连接相机热点 $ssid")
        val network = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Network?> { cont -> holdRequest(request, cont) }
        } ?: return null
        return endpointFor(network, "AP")
    }

    private fun holdRequest(request: NetworkRequest, cont: CancellableContinuation<Network?>) {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                LogBook.i("link", describe(network))
                if (cont.isActive) cont.resume(network)
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (blocked) LogBook.w("link", "系统禁止本应用使用相机 Wi-Fi（网络 $network）")
            }

            override fun onUnavailable() {
                if (cont.isActive) cont.resume(null)
            }

            override fun onLost(network: Network) {
                LogBook.w("link", "相机 Wi-Fi 已断开")
            }
        }
        heldCallback = cb
        cm.requestNetwork(request, cb)
        cont.invokeOnCancellation { }
    }

    /** True when a VPN carries this app's traffic (Z Sync is not excluded from it). */
    fun vpnApplies(): Boolean =
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    /** What decides whether our sockets may use [n]: its capabilities and any VPN. */
    fun describe(n: Network): String {
        @Suppress("DEPRECATION")
        val vpn = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
            .filter { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        val caps = cm.getNetworkCapabilities(n)
        return "相机 Wi-Fi 网络 $n：$caps；VPN ${if (vpn.isEmpty()) "无" else vpn.size.toString() + " 个"}；" +
            "后台数据限制 ${cm.restrictBackgroundStatus}"
    }

    /** Cheap check used while waiting for a switched-off camera: is its PTP/IP port open again? */
    suspend fun reachable(host: String): Boolean =
        host.isNotBlank() && probe(host, currentWifi()?.socketFactory ?: SocketFactory.getDefault(), 1500)

    /** Camera hotspot the phone is already on, if any. */
    suspend fun findWifiOrNull(): CameraEndpoint? = findWifiWithCamera()

    /** True when the phone is on a Wi-Fi network whose gateway answers PTP/IP (camera hotspot). */
    suspend fun cameraHotspotUp(): Boolean = findWifiWithCamera() != null

    private suspend fun findWifiWithCamera(): CameraEndpoint? = withContext(Dispatchers.IO) {
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val ep = endpointFor(n, "AP") ?: continue
            if (probe(ep.host, ep.socketFactory, 1500)) {
                // Keep the network up while we use it.
                if (heldCallback == null) {
                    val cb = object : ConnectivityManager.NetworkCallback() {}
                    runCatching {
                        cm.requestNetwork(
                            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb,
                        )
                        heldCallback = cb
                    }
                }
                return@withContext ep
            }
        }
        null
    }

    /** The camera in AP mode is the DHCP gateway; fall back to Nikon's usual 192.168.1.1. */
    private fun endpointFor(n: Network, via: String): CameraEndpoint? {
        val lp: LinkProperties = cm.getLinkProperties(n) ?: return null
        val gw = lp.dhcpServerAddress?.hostAddress
            ?: lp.routes.firstOrNull { it.hasGateway() && it.gateway is Inet4Address }?.gateway?.hostAddress
            ?: "192.168.1.1"
        return CameraEndpoint(gw, n.socketFactory, n, via)
    }

    // ------------------------------------------------------------------ STA

    /** Current Wi-Fi network (the router the camera also joined). */
    fun currentWifi(): Network? {
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    suspend fun findSta(savedHost: String, sweep: Boolean): CameraEndpoint? {
        val wifi = currentWifi()
        val factory = wifi?.socketFactory ?: SocketFactory.getDefault()
        if (savedHost.isNotBlank() && probe(savedHost, factory, 2000)) {
            return CameraEndpoint(savedHost, factory, wifi, "STA (已保存地址)")
        }
        discoverBonjour(6000)?.let { host ->
            if (probe(host, factory, 2000)) return CameraEndpoint(host, factory, wifi, "STA (Bonjour)")
        }
        if (!sweep) return null
        val lp = wifi?.let { cm.getLinkProperties(it) } ?: return null
        scanSubnet(lp, factory)?.let { return CameraEndpoint(it, factory, wifi, "STA (扫描)") }
        return null
    }

    @SuppressLint("WifiManagerLeak")
    private suspend fun discoverBonjour(timeoutMs: Long): String? {
        val nsd = ctx.getSystemService(NsdManager::class.java) ?: return null
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        multicastLock = wm.createMulticastLock("zsync-mdns").apply { setReferenceCounted(false); acquire() }
        try {
            return withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var listener: NsdManager.DiscoveryListener? = null
                    listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(serviceType: String) = Unit
                        override fun onDiscoveryStopped(serviceType: String) = Unit
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                        override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
                        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                            LogBook.i("link", "Bonjour 发现 ${serviceInfo.serviceName}")
                            @Suppress("DEPRECATION")
                            nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    @Suppress("DEPRECATION")
                                    val host = info.host?.hostAddress
                                    if (host != null && cont.isActive) {
                                        runCatching { nsd.stopServiceDiscovery(listener) }
                                        cont.resume(host)
                                    }
                                }
                            })
                        }
                    }
                    nsd.discoverServices("_ptp._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                    cont.invokeOnCancellation { runCatching { nsd.stopServiceDiscovery(listener) } }
                }
            }
        } finally {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
    }

    private suspend fun scanSubnet(lp: LinkProperties, factory: SocketFactory): String? = coroutineScope {
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return@coroutineScope null
        if (la.prefixLength < 22) return@coroutineScope null // too large to sweep
        val base = la.address.address
        val ip = ((base[0].toInt() and 0xFF) shl 24) or ((base[1].toInt() and 0xFF) shl 16) or
            ((base[2].toInt() and 0xFF) shl 8) or (base[3].toInt() and 0xFF)
        val mask = -1 shl (32 - la.prefixLength)
        val net = ip and mask
        val count = (1 shl (32 - la.prefixLength)) - 2
        LogBook.i("link", "扫描子网 ${la.address.hostAddress}/${la.prefixLength} 的 15740 端口")
        val gate = Semaphore(48)
        val hits = (1..count).map { i ->
            async(Dispatchers.IO) {
                val a = net + i
                if (a == ip) return@async null
                val host = "${(a ushr 24) and 0xFF}.${(a ushr 16) and 0xFF}.${(a ushr 8) and 0xFF}.${a and 0xFF}"
                gate.withPermit { if (probe(host, factory, 400)) host else null }
            }
        }.awaitAll().filterNotNull()
        hits.firstOrNull()
    }

    private suspend fun probe(host: String, factory: SocketFactory, timeoutMs: Int): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            factory.createSocket().use { s: Socket ->
                s.connect(InetSocketAddress(InetAddress.getByName(host), Ptp.PTPIP_PORT), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }
}

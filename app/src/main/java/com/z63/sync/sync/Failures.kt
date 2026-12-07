package com.z63.sync.sync

import com.z63.sync.data.LinkMode
import com.z63.sync.ptp.InitFailException
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * A failed connection attempt in plain words, with what the user can do about it. [opened] says
 * whether a session had been opened in that attempt (a link lost later reads differently from
 * one the camera never accepted).
 */
/** Android refused to bind a socket to the camera's network: a VPN that apps cannot bypass, typically. */
fun isRefusedByPhone(err: Throwable): Boolean =
    generateSequence(err) { it.cause }.any { "EPERM" in it.message.orEmpty() }

/** [vpn]: a VPN carries this app's traffic. */
fun describeFailure(err: Throwable, opened: Boolean, mode: LinkMode, vpn: Boolean = false): String {
    val msg = err.message.orEmpty()
    val closedByCamera = err is EOFException || "连接被相机关闭" in msg || err is SocketException
    return when {
        err is InitFailException -> msg
        "空间不足" in msg -> msg
        isRefusedByPhone(err) -> if (vpn) "VPN 挡住了相机 Wi-Fi。在 VPN 应用里让 Z Sync 不走 VPN（分应用代理或排除应用），再点“立即重试”。"
            else "手机不让 Z Sync 使用相机 Wi-Fi。如果开着 VPN 或代理，让 Z Sync 不走它，再点“立即重试”。"
        !opened && closedByCamera -> "找到了相机，但相机在建立连接时断开了。" + when (mode) {
            LinkMode.AP -> "请在相机上重新进入“连接智能设备 → Wi-Fi 连接”，或关掉相机 Wi-Fi 再打开。"
            LinkMode.STA -> "请确认相机选的是连接这台手机的网络配置，必要时在相机上重新连接。"
            LinkMode.BLE -> "下一次会先用蓝牙请求相机打开 Wi-Fi；仍不行请在相机上重新进入“连接智能设备”。"
        }
        !opened && err is SocketTimeoutException -> "相机没有回应（超时）。确认相机开着、Wi-Fi 没有关闭。"
        opened -> "和相机的连接断了：${msg.ifBlank { err.javaClass.simpleName }}"
        else -> msg.ifBlank { err.javaClass.simpleName }
    }
}

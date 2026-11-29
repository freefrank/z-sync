# Z Sync

[English](README.md)

把尼康 Z 系列相机（按 Z6III 开发）的照片同步到 Android 手机，用来替代 SnapBridge 的传图功能。重点解决 SnapBridge 做不好的几件事：路由器（STA）模式收不到新照片、后台待不住、传输中断后要从头再来。

> **状态：** 还没有在真机相机上测试过。协议代码参考开源的尼康实现，以及对 SnapBridge 2.13.3 的静态分析。已通过针对模拟 PTP/IP 相机的 JVM 测试，也在 Android 14 模拟器上跑通了端到端流程。如果你的机身或固件出问题，请在“日志”页导出日志并提 issue。

## 功能

- **三种连接方式**
  - **相机热点（AP）**：相机作为 Wi-Fi 热点。App 可以自动连接（保存 SSID 和密码后，系统弹一次确认），也可以用你已经连上的热点。热点没有互联网，App 会把连接绑定到这个网络上。
  - **同一局域网（STA）**：按已保存 IP、Bonjour `_ptp._tcp` 或扫描子网 15740 端口找到相机。支持尼康首次连接的配对：App 显示 4 位验证码，和相机屏幕核对后确认，App 自动重连。
  - **蓝牙（实验）**：用尼康自己的 `libLsSec`（已打包，见[限制](#限制)）实现 SnapBridge 的 LSS 协议。App 通过 BLE 让相机打开 Wi-Fi 热点并读出 SSID 和密码，原图再走热点传输，不用在相机菜单里操作。
- **相机关机后接收（实验）**：相机开启“关机时上传”后，关机的相机会广播“有待传照片”。App 通过 BLE 连上，打开经典蓝牙链路，按相机的待传列表逐张取图：默认 200 万像素小图（存为 `原名_2MP.JPG`），也可选原图（蓝牙很慢）。视频跳过。已经用 Wi-Fi 传过的照片只做确认，让相机清掉待传标记。
- **文件类型可多选**：JPEG、HEIF（`.HIF`）、RAW（`.NEF`/`.NRW`）、视频。
- **同步范围**：只同步新照片（第一次连接这台相机之后拍的），或整张卡。也可以在“相机”页带缩略图浏览，手动挑选下载。
- **新照片自动到手**：三层检测，分别是 PTP ObjectAdded 事件、尼康 GetEvent 轮询，以及定时比对文件列表（兼作会话保活）。
- **Wi-Fi 高速传输**：网络读取和写入存储分在两个线程（1 MiB 分块，双缓冲）。可选最多 4 条并行 PTP/IP 连接；相机拒绝多开时，App 记住这台机身的上限并自动回退，被拒的连接不影响主连接。
- **断点续传**：断线后按退避重连，从最后写入的字节继续（`GetPartialObject`；超过 4 GiB 或机身拒绝标准命令时用尼康 `0x9431`）。
- **保存位置**：系统相册（`Pictures/<文件夹>`，不需要存储权限），或任意自选文件夹（SD 卡、U 盘）。可按拍摄日期、按类型分子文件夹。
- **跳过重复**：本地记录已传文件，并检查目标位置有没有同名同大小的文件，清除记录后也不会全部重传。（重装后，系统相册里的旧文件对新安装的 App 不可见，这项检查会失效；自定义文件夹不受影响。）双卡槽备份的相同照片只传一次；名字相同但内容不同的照片另存新名，不会覆盖。
- **失败不死循环**：同一文件连续失败 3 次后暂停重试，可在“相机”页手动重选；手机存储满时暂停队列，不会反复重下。
- **增量读取文件列表**：按相机保存文件信息。第一次同步之后，重连或拍新照片只读取新增的文件。每次连接会抽查几条保存的信息，发现换卡或编号变化就重新完整读取。
- **后台常驻**：前台服务（`connectedDevice|dataSync`），划掉最近任务也继续运行。可选 WakeLock 和 Wi-Fi 高性能锁（只在连上相机时持有）、关闭电池优化入口、开机自启。界面只观察服务状态，重新打开 App 会直接接上正在进行的传输，不会重启连接。

## 相机设置（Z6III）

| 模式 | 相机上的操作 |
|---|---|
| 相机热点 | 网络菜单 → 连接智能设备 → Wi-Fi 连接 → 建立。记下 SSID 和密码填到设置里，或在系统 Wi-Fi 设置里手动连上。 |
| 同一局域网 | 网络菜单 → 连接到计算机 → 网络设置 → 新建配置 → 连上和手机相同的路由器。首次连接时核对 App 和相机上的验证码。 |
| 蓝牙 | 网络菜单 → 连接智能设备 → 配对（蓝牙）→ 开始，然后在 App 设置里点“开始蓝牙配对”，在手机弹出的蓝牙配对框里确认。要关机后接收，还要打开相机的“连接智能设备 → 关机时上传”和 App 的“相机关机后经蓝牙接收照片”。测试时请强行停止 SnapBridge，它占用同一个蓝牙服务。 |

## 安装

从 [Releases](../../releases) 下载 APK。需要 Android 10（API 29）或更高版本。

## 限制

- **蓝牙功能还没在真机上测过。** LSS 加密已经用同一个原生库的相机端核对过，经典蓝牙会话用模拟相机测过；但 BLE 通信流程、RFCOMM 帧格式、由哪一方发起连接，都还没在 Z6III 上验证。0.2.x 的蓝牙配对需要重做（旧握手是自己重写的，nonce 字的顺序错了）。
- **`libLsSec-jni.so` 是尼康的库**，从 SnapBridge 2.13.3 复制，仅供个人使用。它负责认证、会话密钥和 Wi-Fi 密码解密。
- **相机关机后 Wi-Fi 连接一定会断开。** Z Sync 会等待，相机开机几秒内自动重连；打开蓝牙接收时，关机时还没传的照片会走蓝牙。
- 热点模式使用和 SnapBridge 相同的客户端身份（`00112233-4455-6677-8899-AABBCCDDEEFF`，“Android Device”）。局域网模式用每次安装生成的身份和相机配对。清除 App 数据后需要重新配对。
- HIF 存到系统相册时扩展名会变成 `.HEIC`（格式相同），因为 Android 媒体库只保留它认识的扩展名。相册放不下的文件（如 N-RAW `.NEV`）会存到 `Download/<文件夹>`。想把所有文件放在一起并保留原名，请选自定义文件夹。

## 日志上传

“日志”页可以把日志发到一个小型 Cloudflare Worker（`server/log-worker`，存在 KV 里，保留 30 天）。连接出错（最多每 10 分钟一次）或闪退后，App 也会自动上传，可在设置里关闭。上传 token 在构建时从 `ZSYNC_LOG_TOKEN`（或 `~/.android/zsync-release.properties` 里的 `logToken`）写入；读取日志需要另一个 token：

```
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs/<key>
```

在 `server/log-worker` 里运行 `npx wrangler deploy` 部署，再设置 `UPLOAD_TOKEN` 和 `READ_TOKEN` 两个 secret。

## 构建

```
./gradlew testDebugUnitTest assembleRelease
```

Release 签名从环境变量 `ZSYNC_KEYSTORE`、`ZSYNC_KEYSTORE_PASSWORD`、`ZSYNC_KEY_ALIAS`、`ZSYNC_KEY_PASSWORD` 读取，或读 `~/.android/zsync-release.properties`。都没有时用 debug 签名。CI（`.github/workflows/build.yml`）每次推送都会构建，推送 `v*` 标签时发布 GitHub Release。

`ServeFakeCamera` 是默认跳过的 JVM 测试，会在 15740 端口提供一台模拟相机，用于手动端到端测试：`FAKECAM_SERVE=1 ./gradlew testDebugUnitTest --tests '*ServeFakeCamera*' --rerun`。

## 协议来源

- PTP/IP 帧格式：CIPA DC-005；[libgphoto2](https://github.com/gphoto/libgphoto2) `camlibs/ptp2`；[airnef](https://github.com/horshack-dpreview/airnef)
- 尼康 BLE 配对：[furble](https://github.com/gkoh/furble)、[nsg](https://github.com/hurui200320/nsg)
- STA 配对（`0x952B` / `0x935A`）、Bonjour 发现和尼康机身的各种特殊情况：[zf-capture-one-helper](https://github.com/open-nikonz/zf-capture-one-helper)、[LutCameraPro](https://github.com/laodamanbaout/LutCameraPro-)、[Zync](https://github.com/sa1to-asuka/Zync)
- 热点身份、LSS BLE 协议、经典蓝牙帧格式和自动传输命令来自对 SnapBridge 2.13.3 的阅读。仓库打包了该 APK 里尼康的 `libLsSec-jni.so`，不含其他尼康代码。

本项目与尼康无关。Nikon、Z 和 SnapBridge 是株式会社尼康的商标。

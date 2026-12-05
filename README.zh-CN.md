# Z Sync

[English](README.md)

Z Sync 把尼康 Z 系列相机（按 Z6III 开发）的照片同步到 Android 手机，用来替代 SnapBridge 的传图功能。它在三件事上做得更好：路由器（STA）模式下能收到新照片，后台能持续运行，传输中断后可以接着传，不用从头再来。

## 状态

| 部分 | 状态 |
|---|---|
| Wi-Fi，同一路由器（STA） | 已在尼康 Z6III（固件 1.10 和 2.01）上验证 |
| Wi-Fi，相机热点（AP） | 已在尼康 Z6III（固件 1.10）上验证 |
| 蓝牙（LSS 配对、需要时开启相机 Wi-Fi、相机关机后接收） | 已实现；尚未在真机相机上验证 |
| “遥控”页：实时取景、快门 | 已在尼康 Z6III 上验证 |
| “遥控”页：点击对焦、拍摄参数、定时、构图网格 | 仅在模拟相机上测试过 |

如果你的机身或固件出问题，请在“日志”页导出日志并提 issue。

## 功能

- **三种连接方式**
  - **相机热点（AP）**：手机连上相机的 Wi-Fi。保存 SSID 和密码后，App 会自动连接（系统弹一次确认）；也可以使用你已经连上的热点。
  - **同一路由器（STA）**：按已保存的 IP、Bonjour（`_ptp._tcp`）或扫描子网 15740 端口找到相机。首次连接时，App 显示 4 位验证码，和相机上的核对。
  - **蓝牙（实验）**：手机通过 BLE 用 SnapBridge 的 LSS 协议和相机通信，其中的加密部分用 Kotlin 重新实现。App 让相机打开热点并读出 SSID 和密码，原图再走 Wi-Fi 传输，不用在相机菜单里操作。
- **相机关机后接收（实验）**：相机开启“关机时上传”后，关机的相机会广播有待传照片。App 通过经典蓝牙取回：默认是 200 万像素小图，也可以选原图（较慢）。视频跳过。
- **同步内容**：2MP 或 8MP 缩小副本、JPEG/HEIF（`.HIF`）原片、RAW（`.NEF`/`.NRW`）、视频，可任意组合。
- **同步范围**：只同步新照片（第一次连接这台相机之后拍的），或整张卡。
- **缩小副本（2MP / 8MP）**：可选每张照片另存一张缩小的 JPEG（`原名_2MP.JPG` 或 `原名_8MP.JPG`），长边 1920 或 3840 像素，保留拍摄信息。详见[自动同步与缩小副本](#自动同步与缩小副本)。
- **自动发现新照片**：通过 PTP ObjectAdded 事件、尼康 GetEvent 轮询，以及定时比对文件列表发现新照片；定时比对同时保持会话。
- **快速、可续传的传输**：网络读取和文件写入分在两个线程。可以开启最多 4 条并行连接；相机拒绝多开时自动退回单连接。断线后按退避时间重连，从最后写入的字节继续。
- **避免重复**：记录本地传输历史，并检查目标位置有没有同名同大小的文件。双卡槽备份的相同照片只传一次。同名但内容不同的照片另存新名，不会覆盖。
- **失败处理**：同一文件失败 3 次后暂停，直到你在“相机”页重新选中它。手机存储满时暂停队列。
- **快速读取文件列表**：文件信息按相机保存，第一次同步之后只读取新增的文件。
- **后台运行**：前台服务在 App 关闭后继续传输，可以开机自启。界面只观察服务状态，重新打开 App 会接上正在进行的传输。
- **“相机”页**：带缩略图浏览卡上的照片，手动挑选下载（见[“相机”页](#相机页)）。
- **遥控拍摄**：通过 Wi-Fi 实时取景、点击对焦、调拍摄参数、定时拍摄、显示构图网格（见[“遥控”页](#遥控页)）。
- **App 内更新**：见[更新](#更新)。

## 相机设置（Z6III）

| 模式 | 相机上的操作 |
|---|---|
| 相机热点（AP） | 网络菜单 → 连接智能设备 → Wi-Fi 连接 → 建立。记下 SSID 和密码，填到设置里，或在 Android 的 Wi-Fi 设置里手动连上。 |
| 同一路由器（STA） | 网络菜单 → 连接到计算机 → 网络设置 → 新建配置 → 连上和手机相同的路由器。首次连接时，核对 App 和相机上的验证码。 |
| 蓝牙 | 网络菜单 → 连接智能设备 → 配对（蓝牙）→ 开始。然后在 App 设置里点“开始蓝牙配对”，并在 Android 的配对框里确认。要在相机关机后接收，还要打开 连接智能设备 → 关机时上传。先强行停止 SnapBridge，它占用同一个蓝牙服务。 |

## 安装与更新

从 [Releases](../../releases) 下载 APK。需要 Android 10（API 29）或更高版本。

### 更新

- App 启动时会到本仓库的 GitHub Release 检查一次新版本，离线时（例如连着相机热点）静默跳过，不报错。设置 → 版本 显示版本号和构建号，点“检查更新”可手动检查。
- 更新时，App 下载 APK，用 GitHub 给出的摘要校验 SHA-256，然后交给 Android 安装器，由你确认。Android 会要求一次“允许 Z Sync 安装应用”的权限。
- 更新后，被中断的同步会接着继续。
- 从 0.3.1 或更早版本升级，需要手动安装一次新 APK，因为旧版本没有更新功能。
- 0.4.0 不查 GitHub，而是查日志服务上的更新服务（见下文）。

## “相机”页

- 点一张照片，全屏预览。左右滑动切换文件；双指缩放或双击放大。下载按钮保存当前文件。
- 长按照片进入多选，然后用下载菜单选择：2MP / 8MP / 原片 / RAW。
  - **2MP / 8MP**：每张选中照片的一张缩小副本。
  - **原片**：照片的 JPEG 或 HEIF 文件；如果这张照片没有，就取文件本身。
  - **RAW**：照片的 RAW 文件。
  - **视频**总是原样下载。
- 手动下载不受“只同步新照片”范围限制。
- 预览优先使用相机提供的大缩图，否则加载 JPEG/HEIF 原片。只有 RAW 的照片和视频显示小缩图。
- 格子上的标记：✓ 已保存原片，↓ 排队中，! 失败。缩小副本显示为例如“2MP✓”。
- 通过蓝牙收到的 2MP 小图和通过 Wi-Fi 生成的 2MP 副本共用一条记录，同一张照片不会保存两次。

## “遥控”页

- 在“同步”页通过 Wi-Fi 连上相机后可用。只在这个页面打开时运行实时取景。
- 顶部显示曝光模式、电量和剩余可拍张数。
- 画面下方是快门、光圈、ISO、曝光补偿、白平衡和对焦模式。点一项，从相机给出的可选值里挑；ISO 列表最前面是自动 ISO 开关。P、A 档不能改快门，P、S 档不能改光圈；灰色的项点一下会说明原因。不提供 B 门和 T 门。在相机上拨转盘，这里的数值也会跟着变。
- 快门按钮旁的“定时”可设 2、3、5、10 秒自拍定时。倒计时显示在画面上，再按一次快门按钮取消；离开页面也会取消。
- 顶部的“网格”可在画面上叠加三分线或黄金比例线（0.382 / 0.618）。两项选择都会记住。
- 点击画面，对焦点移到点击处并对焦。相机合焦时框变绿，未合焦时变红。
- 圆形按钮在相机存储卡上拍一张，不再重新对焦。拍完后实时取景自动恢复。
- 页面打开期间不开始新的下载，把连接留给实时取景。离开页面后，自动同步会照常传新拍的照片。

## 设置

| 设置项 | 作用 |
|---|---|
| 自动同步哪些文件 | 多选：2MP、8MP、原片（JPEG/HEIF）、RAW、视频。2MP 和 8MP 只能选一个。 |
| 只同步新拍的照片 / 同步卡上全部照片 | 同步范围。之后才勾选的类型，只对之后拍的照片生效（“整张卡”模式除外）。 |
| 保存位置 | 系统相册的 `Pictures/` 下的文件夹（不需要存储权限），或你选的文件夹（SD 卡、U 盘）。 |
| 按拍摄日期 / 按类型分文件夹 | 可选的子文件夹。 |
| 并行连接数 | Wi-Fi 连接数，1 到 4。 |
| 相机热点 SSID / 密码 | 用于连接相机热点。SSID 留空则使用手机当前已连接的热点。 |
| 相机 IP | 可选。留空则自动查找相机。 |
| 相机关机后经蓝牙接收照片 | 关机后接收，可选 2MP 小图或原图。 |
| 保持唤醒 / 开机后自动同步 / 关闭电池优化 | 后台行为。唤醒锁只在连上相机时持有。 |
| 版本 | 版本号、构建号和“检查更新”。 |

### 自动同步与缩小副本

- 缩小副本每张照片一个 JPEG。一张 RAW + JPEG 的照片只生成一个副本。
- 相机能提供自己的缩小图（尼康 `GetLssImage`，0x9522）时直接使用；否则手机下载照片的 JPEG 或 HEIF，再缩小。
- 只拍 RAW 的照片只有相机能出缩图时才有缩小副本。
- 保留拍摄信息（时间、相机、镜头、曝光、GPS）。

## 限制

- **蓝牙还没有在真机相机上验证。** BLE 通信流程、RFCOMM 帧格式，以及由哪一方发起连接，都还没在 Z6III 上测过。0.2.x 的蓝牙配对需要重做：旧握手的 nonce 字顺序错了。
- **相机关机后 Wi-Fi 连接会断开。** Z Sync 会等待，相机开机几秒内自动重连。打开蓝牙接收时，关机时还没传的照片会走蓝牙。
- **客户端身份**：热点模式使用和 SnapBridge 相同的客户端身份。局域网模式使用每次安装生成的身份，并与相机配对。清除 App 数据后需要重新配对。
- **HIF 存入相册**时扩展名变为 `.HEIC`（格式相同），因为 Android 媒体库只保留它认识的扩展名。相册放不下的文件（如 N-RAW `.NEV`）会存到 `Download/<文件夹>`。想保留原名，请选择自定义文件夹。
- **重装 App 后**，相册里的重复检查看不到旧文件，因为 Android 只让 App 看到它自己创建的媒体文件。自定义文件夹不受影响。

## 日志上传与更新服务（`server/log-worker`）

`server/log-worker` 是一个小型 Cloudflare Worker，数据存在 KV 里，承担两项工作：

1. **日志上传。** “日志”页可以手动上传；连接出错（最多每 10 分钟一次）或闪退后，App 也会自动上传。日志保留 30 天。可在设置里关闭自动上传。
2. **给 0.4.0 用的更新服务。** 0.4.0 到这个 Worker 检查更新，之后的版本直接读 GitHub Release。要让 0.4.0 收到某个版本，在本机运行 `scripts/publish-update.sh vX.Y.Z` 发布（需要 `gh`，以及 `~/.android/zsync-release.properties` 里的 `publishToken`）。

| 方法和路径 | token | 用途 |
|---|---|---|
| `POST /upload` | `UPLOAD_TOKEN` | App 上传日志 |
| `GET /logs`、`GET /logs/<key>` | `READ_TOKEN` | 列出和读取日志 |
| `POST /release` | `PUBLISH_TOKEN` | 发布 APK（multipart：`code`、`name`、`notes`、`apk`） |
| `GET /update`、`GET /update/apk` | `UPLOAD_TOKEN` 或 `READ_TOKEN` | 0.4.0 检查并下载最新 APK |

读取日志：

```
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs/<key>
```

部署步骤：

1. 在 `server/log-worker` 里运行 `npx wrangler deploy`。
2. 设置 secret：`npx wrangler secret put UPLOAD_TOKEN`、`READ_TOKEN` 和 `PUBLISH_TOKEN`。

发布用的 key 以 `rel:` 开头，永不过期，并且不会出现在 `/logs` 列表里。

上传 token 在构建时从 `ZSYNC_LOG_TOKEN` 写入 App（或 `~/.android/zsync-release.properties` 里的 `logToken`）。

## 构建

```
./gradlew testDebugUnitTest assembleRelease
```

Release 签名从环境变量 `ZSYNC_KEYSTORE`、`ZSYNC_KEYSTORE_PASSWORD`、`ZSYNC_KEY_ALIAS`、`ZSYNC_KEY_PASSWORD` 读取，或读取 `~/.android/zsync-release.properties`。都没有时，release 版用 debug 签名。

CI（`.github/workflows/build.yml`）在推送到 `main`、提交 pull request 和推送标签时运行单元测试并构建 APK。推送 `v*` 标签还会：

- 用标签作为版本名，用 GitHub 运行编号加 100 作为版本号；
- 创建 GitHub Release，只附 APK，发布说明取自 `CHANGELOG.md` 中对应的条目。App 从这个 Release 更新。

## 协议来源

- PTP/IP 帧格式：CIPA DC-005；[libgphoto2](https://github.com/gphoto/libgphoto2) `camlibs/ptp2`；[airnef](https://github.com/horshack-dpreview/airnef)。
- 尼康 BLE 配对：[furble](https://github.com/gkoh/furble)、[nsg](https://github.com/hurui200320/nsg)。
- STA 配对（`0x952B` / `0x935A`）、Bonjour 发现和尼康机身的各种特殊情况：[zf-capture-one-helper](https://github.com/open-nikonz/zf-capture-one-helper)、[LutCameraPro](https://github.com/laodamanbaout/LutCameraPro-)、[Zync](https://github.com/sa1to-asuka/Zync)。
- 热点身份、LSS BLE 协议、经典蓝牙帧格式和自动传输命令来自对 SnapBridge 2.13.3 的阅读。LSS 加密（认证、会话密钥、Wi-Fi 密码解密）是对其中 `libLsSec-jni.so` 的 Kotlin 重新实现，并用从该库采集的测试向量核对过。仓库不含任何尼康代码或二进制文件。

本项目与尼康无关。Nikon、Z 和 SnapBridge 是株式会社尼康的商标。

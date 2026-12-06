# Z Sync

[English](README.md)

Z Sync 把尼康 Z 系列相机的照片同步到 Android 手机，按 Z6III 开发。和 SnapBridge 比，它在路由器模式下能收到新照片，能在后台一直运行，传输中断后接着传。

## 状态

| 部分 | 状态 |
|---|---|
| Wi-Fi，同一路由器（STA） | 已在 Z6III（固件 1.10、2.01）上验证 |
| Wi-Fi，相机热点（AP） | 已在 Z6III（固件 1.10）上验证 |
| 蓝牙（配对、按需开 Wi-Fi、关机后接收） | 未在真机上验证 |
| “遥控”页：实时取景、快门、点击对焦、光圈 | 已在 Z6III 上验证 |
| “遥控”页：其他参数、定时、构图线、竖拍转正 | 只在模拟相机上测过 |

出问题时，在“设置 → 排查问题 → 查看日志”导出日志并提 issue。

## 功能

- **连接**：相机热点（AP）、同一路由器（STA），或蓝牙（实验）：用蓝牙让相机打开 Wi-Fi，文件走 Wi-Fi。
- **相机关机后接收（实验）**：待传照片经经典蓝牙取回，可选 2MP 小图或原图。视频跳过。
- **同步内容**：2MP 或 8MP 副本、JPEG/HEIF（`.HIF`）、RAW（`.NEF`/`.NRW`）、视频，任意组合。
- **同步范围**：只同步新照片（第一次连上这台相机之后拍的），或整张卡。
- **传输**：最多 4 条并行连接；断线后从最后写入的字节续传。
- **避免重复**：按传输记录和目标位置的同名同大小文件跳过。同名不同内容的文件另存新名。
- **失败处理**：同一文件失败 3 次后暂停，等你重试。手机存储满时停止队列。
- **后台运行**：前台服务，可开机自启。
- **“相机”页**：浏览存储卡，挑选下载（见[“相机”页](#相机页)）。
- **“遥控”页**：实时取景、对焦、调参数、定时、构图线（见[“遥控”页](#遥控页)）。

## 相机设置（Z6III）

| 模式 | 相机上的操作 |
|---|---|
| 相机热点（AP） | 网络菜单 → 连接智能设备 → Wi-Fi 连接 → 建立。把 SSID 和密码填到设置里，或在 Android 的 Wi-Fi 设置里连上。 |
| 同一路由器（STA） | 网络菜单 → 连接到计算机 → 网络设置 → 新建配置，连上手机所在的路由器。首次连接时核对验证码。 |
| 蓝牙 | 网络菜单 → 连接智能设备 → 配对（蓝牙）→ 开始，再在设置里点“开始蓝牙配对”。要关机后接收，还要打开“关机时上传”。先强行停止 SnapBridge。 |

## 安装与更新

从 [Releases](../../releases) 下载 APK。需要 Android 10 或更高版本。

- App 启动时检查最新的 GitHub Release；“设置 → 版本 → 检查更新”可手动检查。
- 更新包按 GitHub 给出的 SHA-256 校验，再交给 Android 安装器。
- 0.3.1 及更早版本需要手动安装一次。

## “相机”页

- 点照片全屏看；左右滑切换，双指或双击放大。
- 长按多选。下载菜单只列出选中文件有的格式：2MP、8MP、原片（这张照片的 JPEG/HEIF）、RAW、原视频。
- 手动下载不受“只同步新照片”限制。
- 格子标记：✓ 已保存，↓ 排队中，! 失败；缩小副本显示为“2MP✓”。
- 蓝牙收到的 2MP 小图和 Wi-Fi 生成的 2MP 副本算同一个文件。

## “遥控”页

- 需要“同步”页已经通过 Wi-Fi 连上相机。只在打开这一页时取景，期间新的下载会等你离开再开始。
- 亮度、ISO、光圈、快门用刻度盘，白平衡用按钮。刻度盘停下后才发给相机；相机不接受就弹回原值。
- 长按某项恢复默认（亮度回 ±0，ISO 和白平衡回自动）。被锁定的项点一下会说明原因。不提供 B 门和 T 门。
- 定时：2、3、5、10 秒。构图线：关、三分线、黄金螺旋（可选朝哪个角）。右上角的旋转图标手动转画面。
- 点画面在那里对焦：合焦显示绿框，没合焦显示红框。
- 快门键直接拍，不重新对焦。只有相机真的拍了才有反馈；相机拒绝时，原因显示在快门键旁边。

## 设置

| 设置项 | 作用 |
|---|---|
| 自动同步哪些文件 | 缩小副本：不要 / 2MP / 8MP。原文件：JPEG/HEIF、RAW、视频，任选。至少保留一种。之后才打开的类型只对之后拍的照片生效，“整张卡”模式除外。 |
| 从现在起才算“新照片” | 连着相机时可用，确认后这张卡上已有的照片不再算新照片。其他相机不受影响。 |
| 保存位置 | `Pictures/` 下的文件夹，或任意文件夹（SD 卡、U 盘）。可按日期、类型分子文件夹。 |
| 连接设置 | 只显示当前连接方式的，其余在“其他连接方式的设置”里。输入框在按完成、离开输入框或离开页面时保存。 |
| 相机关机后用蓝牙接收照片 | 小图或原图。 |
| 蓝牙配对 | 配对、查看是否可用、忘记相机（会确认）。 |
| 后台运行 | 连着相机时保持唤醒、开机自启、电池优化。 |
| 排查问题 | 查看日志、上传日志、出错后自动上传。 |
| 传输记录 | 已记录数量、清除传输记录。 |

### 缩小副本

- 每张照片一个 JPEG（`原名_2MP.JPG` / `原名_8MP.JPG`），长边 1920 或 3840 像素，保留 EXIF。RAW + JPEG 只出一个副本。
- 相机能生成（`GetLssImage`，0x9522）就用相机的，否则手机从 JPEG/HEIF 缩小。只有 RAW 的照片只能用相机生成的。

## 限制

- 蓝牙没在真机 Z6III 上测过。0.2.x 的蓝牙配对要重做。
- 相机关机后 Wi-Fi 断开；相机再开机后 Z Sync 会重连。
- 路由器模式按安装生成身份配对，清除 App 数据后要重新配对。
- 存进相册时，`.HIF` 变成 `.HEIC`，相册不收的文件（如 `.NEV`）放到 `Download/<文件夹>`。要保留原名，选自定义文件夹。
- 重装后，相册里的旧文件查不到，去重会失效。自定义文件夹不受影响。

## 日志上传与更新服务（`server/log-worker`）

Cloudflare Worker + KV。日志在手动上传、连接出错（最多每 10 分钟一次）和闪退后上传，保留 30 天。它也为 0.4.0 提供更新，用 `scripts/publish-update.sh vX.Y.Z` 发布（需要 `gh`，以及 `~/.android/zsync-release.properties` 里的 `publishToken`）。

| 方法和路径 | Token | 用途 |
|---|---|---|
| `POST /upload` | `UPLOAD_TOKEN` | 上传日志 |
| `GET /logs`、`GET /logs/<key>` | `READ_TOKEN` | 列出和读取日志 |
| `POST /release` | `PUBLISH_TOKEN` | 发布 APK（multipart：`code`、`name`、`notes`、`apk`） |
| `GET /update`、`GET /update/apk` | `UPLOAD_TOKEN` 或 `READ_TOKEN` | 0.4.0 检查和下载更新 |

```
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs/<key>
```

部署：在 `server/log-worker` 运行 `npx wrangler deploy`，再用 `npx wrangler secret put` 设置 `UPLOAD_TOKEN`、`READ_TOKEN`、`PUBLISH_TOKEN`。发布记录的 key 以 `rel:` 开头，不过期，不出现在 `/logs`。App 的上传 token 来自 `ZSYNC_LOG_TOKEN` 或 `~/.android/zsync-release.properties` 里的 `logToken`。

## 构建

```
./gradlew testDebugUnitTest assembleRelease
```

签名从环境变量或 `~/.android/zsync-release.properties` 读取 `ZSYNC_KEYSTORE`、`ZSYNC_KEYSTORE_PASSWORD`、`ZSYNC_KEY_ALIAS`、`ZSYNC_KEY_PASSWORD`；没有就用 debug 签名。

CI（`.github/workflows/build.yml`）在推送 `main`、PR 和 tag 时测试并构建。推送 `v*` tag 时，tag 作版本名，运行号 + 100 作版本号，并用 APK 和 `CHANGELOG.md` 里对应的条目发布 GitHub Release。

## 协议来源

- PTP/IP：CIPA DC-005；[libgphoto2](https://github.com/gphoto/libgphoto2) `camlibs/ptp2`；[airnef](https://github.com/horshack-dpreview/airnef)。
- 尼康 BLE 配对：[furble](https://github.com/gkoh/furble)、[nsg](https://github.com/hurui200320/nsg)。
- STA 配对（`0x952B` / `0x935A`）、Bonjour 和尼康的特殊行为：[zf-capture-one-helper](https://github.com/open-nikonz/zf-capture-one-helper)、[LutCameraPro](https://github.com/laodamanbaout/LutCameraPro-)、[Zync](https://github.com/sa1to-asuka/Zync)。
- AP 身份、LSS BLE 协议、经典蓝牙帧格式和自动传输操作：来自阅读 SnapBridge 2.13.3。LSS 加密用 Kotlin 重新实现了它的 `libLsSec-jni.so`，用抓到的向量测试（[LsSecTest](app/src/test/java/com/z63/sync/LsSecTest.kt)）。不包含尼康的代码或二进制文件。

与尼康无关。Nikon、Z 和 SnapBridge 是尼康公司的商标。

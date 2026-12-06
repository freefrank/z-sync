# Z Sync

[中文说明](README.zh-CN.md)

Z Sync copies photos from a Nikon Z camera (developed for the Z6III) to an Android phone. It replaces SnapBridge's transfer feature and does three things better: it picks up new shots in router mode, keeps running in the background, and resumes an interrupted transfer instead of starting over.

## Status

| Part | Status |
|---|---|
| Wi-Fi, same router (STA) | Verified on a Nikon Z6III, firmware 1.10 and 2.01 |
| Wi-Fi, camera hotspot (AP) | Verified on a Nikon Z6III, firmware 1.10 |
| Bluetooth (LSS pairing, camera Wi-Fi on request, receive while camera is off) | Implemented; not yet verified on a real camera |
| Remote tab: live view, shutter, tap to focus, setting the aperture | Verified on a Nikon Z6III |
| Remote tab: other shooting settings, self-timer, grid, portrait turn | Tested against a simulated camera only |

If something fails with your body or firmware, export the log (Settings → 排查问题 → 查看日志) and open an issue.

## Features

- **Three ways to connect**
  - **Camera hotspot (AP):** the phone joins the camera's Wi-Fi. Save the SSID and password and the app joins for you (one system prompt), or use a hotspot you already joined.
  - **Same router (STA):** finds the camera by saved IP, Bonjour (`_ptp._tcp`) or a scan of port 15740 on the subnet. On first connection the app shows a 4-digit code to compare with the camera.
  - **Bluetooth (experimental):** the phone talks to the camera over BLE using SnapBridge's LSS protocol, with its crypto reimplemented in Kotlin. The app asks the camera to turn on its hotspot and reads the SSID and password, so originals move over Wi-Fi without touching the camera menu.
- **Receive while the camera is off (experimental):** with "Upload while off" on the camera, a switched-off camera advertises pending pictures. The app fetches them over Bluetooth Classic: a 2 MP preview by default, or the original if you choose (slow). Videos are skipped.
- **What to sync:** any combination of a 2MP or 8MP copy, the JPEG/HEIF (`.HIF`) original, RAW (`.NEF`/`.NRW`) and video.
- **Scope:** only new shots (taken after the first connection to that camera), or the whole card.
- **Resized copies (2MP / 8MP):** optionally save one resized JPEG per shot (`NAME_2MP.JPG` or `NAME_8MP.JPG`), long edge 1920 or 3840 px, with the shooting EXIF kept. See [Auto sync](#auto-sync-and-resized-copies).
- **Automatic detection:** new photos are found from PTP events, Nikon GetEvent polling and a periodic listing check that also keeps the session alive.
- **Fast, resumable transfer:** network reads and file writes run on separate threads. Up to 4 parallel links can be enabled; a camera that refuses extra links falls back to one. A dropped link reconnects with backoff and continues from the last written byte.
- **Duplicate handling:** a local history plus a same-name, same-size check at the destination. Identical copies on both card slots transfer once. A different file with a reused name is saved under a new name.
- **Failure handling:** a file that fails 3 times pauses until you pick it again. A full phone stops the queue.
- **Fast file lists:** file metadata is stored per camera, so after the first sync only new files are read.
- **Background operation:** a foreground service keeps the transfer running after the app is closed. It can start on boot. The UI only observes the service, so reopening the app reattaches to the running transfer.
- **Camera tab:** browse the card with thumbnails and download a hand-picked selection (see [Camera tab](#camera-tab)).
- **Remote shooting:** live view, tap to focus, shooting settings, a self-timer and a composition grid over Wi-Fi (see [Remote tab](#remote-tab)).
- **In-app update:** see [Updates](#updates).

## Camera setup (Z6III)

| Mode | On the camera |
|---|---|
| Hotspot (AP) | Network menu → Connect to smart device → Wi-Fi connection → Establish. Note the SSID and password, then enter them in Settings, or join the network in Android's Wi-Fi settings. |
| Router (STA) | Network menu → Connect to computer → Network settings → Create profile → join the same router as the phone. On first connection, compare the code in the app with the one on the camera. |
| Bluetooth | Network menu → Connect to smart device → Pairing (Bluetooth) → Start. Then tap "开始蓝牙配对" in Settings and confirm Android's pairing prompt. To receive while the camera is off, also turn on Connect to smart device → Upload while off. Force-stop SnapBridge first: it uses the same Bluetooth service. |

## Install and update

Download the APK from [Releases](../../releases). Requires Android 10 (API 29) or later.

### Updates

- The app checks this repo's latest GitHub release once at startup, silently; it shows no error when offline (for example on the camera hotspot). Settings → 版本 shows the version and build number; tap 检查更新 to check manually.
- An update downloads the APK, checks its SHA-256 against the digest GitHub lists for it and hands it to the Android installer, which asks you to confirm. Android asks once for permission to let Z Sync install apps.
- An interrupted sync resumes after the update.
- Updating from 0.3.1 or older needs one manual install of the new APK, because those versions have no updater.
- 0.4.0 checks the update service on the log worker instead of GitHub (see below).

## Camera tab

- Tap a picture to open it full screen. Swipe between files; pinch or double-tap to zoom. The download button saves the current file.
- Long-press a picture to select several, then use the download menu: 2MP / 8MP / 原片 / RAW.
  - **2MP / 8MP:** one resized copy of each selected shot.
  - **原片:** the shot's JPEG or HEIF. If the shot has none, the file itself.
  - **RAW:** the shot's RAW file.
  - **Videos** always download as they are.
- Manual downloads ignore the "new only" scope.
- Preview uses the camera's large thumbnail when it offers one, otherwise the JPEG/HEIF original. RAW-only shots and videos show the small thumbnail.
- Tile marks: ✓ original saved, ↓ queued, ! failed. A resized copy shows as, for example, "2MP✓".
- A 2MP picture received over Bluetooth and a 2MP copy made over Wi-Fi share one record, so the picture is not saved twice.

## Remote tab

- Works over Wi-Fi once the Sync tab is connected to the camera. Live view runs only while the tab is open.
- The picture sits at the top, with exposure mode, battery, shots remaining and the time of the last shot over its top edge. All buttons are at the bottom of the screen. When no camera is connected, the tab says so and 去连接相机 opens the Sync tab.
- Below the picture: 亮度 (exposure compensation), ISO, aperture, shutter speed and white balance. Tap one to open its panel, which shows the current value in large type and a one-line hint on what it does. 亮度, ISO, aperture and shutter speed use a ruler dial: drag it, fling it or tap a tick. The phone ticks for every value passed and a little firmer on whole stops (亮度 ±0 and +1, F4 and F5.6), which have long, numbered ticks. The value goes to the camera once the dial stops; if the camera refuses it, the dial turns back to the camera's value. Whole stops of 亮度 read "+1", without a decimal. The ISO dial starts with 自动 (auto ISO). White balance uses buttons.
- Long-press a setting to put it back: 亮度 to ±0, ISO and white balance to auto. Shutter speed cannot be changed in P and A, aperture not in P and S; a locked setting tells you why when tapped. Bulb and time are not offered. Turning a dial on the camera updates the values.
- 定时, right of the shutter button, sets a self-timer of 2, 3, 5 or 10 seconds. The countdown shows over the picture; press the shutter button again to cancel. Leaving the tab cancels it too.
- 构图线, left of the shutter button, cycles through off, rule-of-thirds lines and a golden spiral. With the spiral on, the button next to it moves the spiral's centre to another corner (右下, 左下, 左上, 右上). The choices are remembered.
- The picture is turned to match the orientation the camera reports, so an upright camera gives an upright picture that fills most of the screen. 旋转, right of the shutter button, turns it by hand if it comes out wrong.
- Tap the picture to move the focus point there and focus. The box turns green when the camera reports focus and red when it does not.
- The round button takes a picture on the camera's card, without refocusing. Live view comes back after the shot.
- While the tab is open, no new downloads start, so live view gets the connection. Auto sync picks up the new shots after you leave the tab.

## Settings

| Setting | What it does |
|---|---|
| 自动同步哪些文件 | 缩小副本: 不要 / 2MP / 8MP (one choice). 原文件: any of JPEG/HEIF, RAW, 视频. At least one kind stays on. |
| 只同步新拍的照片 / 同步卡上全部照片 | Scope. A pick you switch on later applies only to shots taken after that (not in "whole card" mode). |
| 从现在起才算“新照片” | Needs a connected camera. After a confirmation, shots already on that camera's card no longer count as new. Other cameras keep their own starting point. |
| 保存位置 | System gallery folder under `Pictures/` (no storage permission needed), or a folder you choose (SD card, USB drive). |
| 按拍摄日期 / 按类型分文件夹 | Optional subfolders. |
| Connection settings | Only the mode chosen on the 同步 tab is shown; 其他连接方式的设置 opens the rest. Text fields save on their own when you press Done, move to another field or leave the page. |
| 相机 IP / 同时用几条连接下载 | Same router: optional camera IP (empty finds the camera automatically) and 1 to 4 Wi-Fi links. |
| 相机 Wi-Fi 名称 / 密码 | Camera hotspot. Leave the name empty to use the hotspot the phone is already on. |
| 相机关机后用蓝牙接收照片 | Receive while the camera is off. Choose 小图 or 原图. |
| 蓝牙配对 | Pairs the camera, shows whether Bluetooth wake-up and receive-while-off are ready, and asks before 忘记相机. |
| 传输时不让手机休眠 / 开机自动同步 / 关闭电池优化 | Background behaviour. The wake lock is held only while a camera is connected. |
| 版本 | Version, build number and 检查更新. |
| 排查问题 | 查看日志, 上传日志 and automatic upload after errors. |
| 传输记录 | Count of recorded transfers and 清除传输记录. |

### Auto sync and resized copies

- A resized copy is one JPEG per shot. A RAW + JPEG pair gives one copy.
- The camera's own resized image (Nikon `GetLssImage`, 0x9522) is used when the camera offers it. Otherwise the phone downloads the shot's JPEG or HEIF and shrinks it.
- A RAW-only shot gets a resized copy only when the camera makes it.
- Shooting EXIF (time, camera, lens, exposure, GPS) is kept.

## Limits

- **Bluetooth is not yet verified on a real camera.** The BLE conversation, the RFCOMM framing and which side connects have not been tested on a Z6III. Bluetooth pairing from 0.2.x must be redone; the old handshake had the nonce words in the wrong order.
- **Wi-Fi ends when the camera turns off.** Z Sync waits and reconnects a few seconds after the camera is switched on again. With Bluetooth receive on, pictures still pending at power-off come over Bluetooth.
- **Client identity:** hotspot mode uses the same client identity as SnapBridge. Router mode uses a per-install identity that the camera pairs with. Clearing app data means pairing again.
- **HIF in the gallery** gets the extension `.HEIC` (same format), because Android's media store only keeps extensions it knows. Files the gallery cannot hold (such as N-RAW `.NEV`) go to `Download/<folder>`. To keep original names, choose a custom folder.
- **After reinstalling**, the gallery duplicate check cannot see old files, because Android only shows an app its own media. A custom folder is not affected.

## Log upload and update service (`server/log-worker`)

`server/log-worker` is a small Cloudflare Worker with KV storage. It does two jobs:

1. **Log upload.** Settings → 排查问题 uploads the log on request, and the app uploads on its own after a connection error (at most every 10 minutes) and after a crash. Logs are kept 30 days. Turn automatic upload off in Settings.
2. **Update service for 0.4.0.** 0.4.0 checks this worker for updates; later versions read GitHub releases directly. To offer a release to 0.4.0, publish it from your machine with `scripts/publish-update.sh vX.Y.Z` (needs `gh` and `publishToken` in `~/.android/zsync-release.properties`).

| Method and path | Token | Purpose |
|---|---|---|
| `POST /upload` | `UPLOAD_TOKEN` | App uploads a log |
| `GET /logs`, `GET /logs/<key>` | `READ_TOKEN` | List and read logs |
| `POST /release` | `PUBLISH_TOKEN` | Publish an APK (multipart: `code`, `name`, `notes`, `apk`) |
| `GET /update`, `GET /update/apk` | `UPLOAD_TOKEN` or `READ_TOKEN` | 0.4.0 checks for and downloads the latest APK |

Read logs:

```
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs/<key>
```

Setup:

1. In `server/log-worker`, run `npx wrangler deploy`.
2. Set the secrets: `npx wrangler secret put UPLOAD_TOKEN`, `READ_TOKEN` and `PUBLISH_TOKEN`.

Release keys start with `rel:`, never expire, and are hidden from `/logs`.

The upload token is compiled into the app from `ZSYNC_LOG_TOKEN` (or `logToken` in `~/.android/zsync-release.properties`).

## Build

```
./gradlew testDebugUnitTest assembleRelease
```

Release signing reads `ZSYNC_KEYSTORE`, `ZSYNC_KEYSTORE_PASSWORD`, `ZSYNC_KEY_ALIAS` and `ZSYNC_KEY_PASSWORD` from the environment, or from `~/.android/zsync-release.properties`. Without them the release build is debug-signed.

CI (`.github/workflows/build.yml`) runs the unit tests and builds the APK on pushes to `main`, on pull requests and on tags. Pushing a `v*` tag also:

- uses the tag as the version name, and the GitHub run number plus 100 as the version code;
- creates a GitHub release with the APK only, using the matching entry in `CHANGELOG.md` as the release notes. The app updates from this release.

## Protocol sources

- PTP/IP framing: CIPA DC-005; [libgphoto2](https://github.com/gphoto/libgphoto2) `camlibs/ptp2`; [airnef](https://github.com/horshack-dpreview/airnef).
- Nikon BLE pairing: [furble](https://github.com/gkoh/furble), [nsg](https://github.com/hurui200320/nsg).
- STA pairing (`0x952B` / `0x935A`), Bonjour discovery and Nikon quirks: [zf-capture-one-helper](https://github.com/open-nikonz/zf-capture-one-helper), [LutCameraPro](https://github.com/laodamanbaout/LutCameraPro-), [Zync](https://github.com/sa1to-asuka/Zync).
- The AP identity, the LSS BLE protocol, the Bluetooth Classic framing and the auto-transfer operations come from reading SnapBridge 2.13.3. The LSS crypto (challenge, session key, Wi-Fi credential cipher) is a Kotlin reimplementation of its `libLsSec-jni.so`, checked against vectors captured from that library. No Nikon code or binaries are included.

Not affiliated with Nikon. Nikon, Z and SnapBridge are trademarks of Nikon Corporation.

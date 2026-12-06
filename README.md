# Z Sync

[中文说明](README.zh-CN.md)

Z Sync copies photos from a Nikon Z camera to an Android phone. Built for the Z6III. Compared with SnapBridge it picks up new shots in router mode, keeps running in the background and resumes interrupted transfers.

## Status

| Part | Status |
|---|---|
| Wi-Fi, same router (STA) | Verified on a Z6III, firmware 1.10 and 2.01 |
| Wi-Fi, camera hotspot (AP) | Verified on a Z6III, firmware 1.10 |
| Bluetooth (pairing, Wi-Fi on request, receive while off) | Not verified on a real camera |
| Remote tab: live view, shutter, tap to focus, aperture | Verified on a Z6III |
| Remote tab: other settings, self-timer, grid, portrait turn | Simulated camera only |

Problems: export the log (Settings → 排查问题 → 查看日志) and open an issue.

## Features

- **Connection:** camera hotspot (AP), same router (STA), or Bluetooth (experimental), which asks the camera to turn on Wi-Fi and moves files over it.
- **Receive while the camera is off (experimental):** pending pictures come over Bluetooth Classic as 2 MP previews or originals. Videos are skipped.
- **What to sync:** a 2MP or 8MP copy, JPEG/HEIF (`.HIF`), RAW (`.NEF`/`.NRW`) and video, in any combination.
- **Scope:** new shots only (taken after the first connection to that camera), or the whole card.
- **Transfer:** up to 4 parallel links; resumes from the last written byte after a drop.
- **Duplicates:** skipped by history and by same name and size at the destination. A different file with a reused name gets a new name.
- **Failures:** a file that fails 3 times waits until you retry it. A full phone stops the queue.
- **Background:** foreground service, optional start on boot.
- **Camera tab:** browse the card and download a selection ([Camera tab](#camera-tab)).
- **Remote tab:** live view, focus, settings, self-timer, grid ([Remote tab](#remote-tab)).

## Camera setup (Z6III)

| Mode | On the camera |
|---|---|
| Hotspot (AP) | Network menu → Connect to smart device → Wi-Fi connection → Establish. Enter the SSID and password in Settings, or join the network in Android's Wi-Fi settings. |
| Router (STA) | Network menu → Connect to computer → Network settings → Create profile, on the phone's router. Compare the code on first connection. |
| Bluetooth | Network menu → Connect to smart device → Pairing (Bluetooth) → Start, then 开始蓝牙配对 in Settings. For receive while off, also turn on Upload while off. Force-stop SnapBridge first. |

## Install and update

Download the APK from [Releases](../../releases). Android 10 or later.

- The app checks the latest GitHub release at startup. Settings → 版本 → 检查更新 checks by hand.
- Updates are checked against the SHA-256 GitHub lists, then installed through Android's installer.
- 0.3.1 and older need one manual install.

## Camera tab

- Tap a picture for full screen; swipe between files, pinch or double-tap to zoom.
- Long-press to select several. The download menu lists only the formats the selection has: 2MP, 8MP, 原片 (the shot's JPEG/HEIF), RAW, 原视频.
- Manual downloads ignore the "new only" scope.
- Tile marks: ✓ saved, ↓ queued, ! failed; "2MP✓" for a resized copy.
- A 2MP picture received over Bluetooth and one made over Wi-Fi count as the same file.

## Remote tab

- Needs the Sync tab connected over Wi-Fi. Live view runs only while the tab is open, and new downloads wait until you leave.
- 亮度, ISO, aperture and shutter speed use a ruler dial; white balance uses buttons. A value goes to the camera when the dial stops; a refused value springs back.
- Long-press a setting to reset it (亮度 to ±0, ISO and white balance to auto). Locked settings say why when tapped. Bulb and time are not offered.
- 定时: 2, 3, 5 or 10 s self-timer. 构图线: off, thirds, or a golden spiral into any corner. The rotate icon at the top right turns the picture by hand.
- Tap the picture to focus there: green box when focused, red when not.
- The shutter button shoots without refocusing. Feedback comes only when the camera takes the picture; a refusal shows by the button.

## Settings

| Setting | What it does |
|---|---|
| 自动同步哪些文件 | 缩小副本: 不要 / 2MP / 8MP. 原文件: any of JPEG/HEIF, RAW, 视频. At least one stays on. A pick switched on later applies only to later shots, except in whole-card mode. |
| 从现在起才算“新照片” | With a camera connected, and after confirming: shots on that card stop counting as new. Other cameras are unaffected. |
| 保存位置 | A folder under `Pictures/`, or any folder (SD card, USB drive). Optional date and type subfolders. |
| Connection settings | Only the current mode's; the rest under 其他连接方式的设置. Fields save on Done, on leaving the field or the page. |
| 相机关机后用蓝牙接收照片 | 小图 or 原图. |
| 蓝牙配对 | Pair, check readiness, 忘记相机 (with confirmation). |
| 后台运行 | Wake lock while connected, start on boot, battery optimisation. |
| 排查问题 | 查看日志, 上传日志, automatic upload after errors. |
| 传输记录 | Count and 清除传输记录. |

### Resized copies

- One JPEG per shot (`NAME_2MP.JPG` / `NAME_8MP.JPG`), long edge 1920 or 3840 px, EXIF kept. A RAW + JPEG pair gives one copy.
- Made by the camera (`GetLssImage`, 0x9522) when it can, otherwise by the phone from the JPEG/HEIF. RAW-only shots get a copy only from the camera.

## Limits

- Bluetooth is untested on a real Z6III. Pairings from 0.2.x must be redone.
- Wi-Fi ends when the camera turns off; Z Sync reconnects once it is back on.
- Router mode pairs a per-install identity: clearing app data means pairing again.
- In the gallery, `.HIF` becomes `.HEIC` and unsupported files (such as `.NEV`) go to `Download/<folder>`. Choose a custom folder to keep original names.
- After a reinstall, the gallery duplicate check cannot see old files. Custom folders are unaffected.

## Log upload and update service (`server/log-worker`)

Cloudflare Worker with KV. Logs upload on request, after a connection error (at most every 10 minutes) and after a crash; kept 30 days. It also serves updates to 0.4.0, published with `scripts/publish-update.sh vX.Y.Z` (needs `gh` and `publishToken` in `~/.android/zsync-release.properties`).

| Method and path | Token | Purpose |
|---|---|---|
| `POST /upload` | `UPLOAD_TOKEN` | Upload a log |
| `GET /logs`, `GET /logs/<key>` | `READ_TOKEN` | List and read logs |
| `POST /release` | `PUBLISH_TOKEN` | Publish an APK (multipart: `code`, `name`, `notes`, `apk`) |
| `GET /update`, `GET /update/apk` | `UPLOAD_TOKEN` or `READ_TOKEN` | Update check and download for 0.4.0 |

```
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs/<key>
```

Setup: `npx wrangler deploy` in `server/log-worker`, then `npx wrangler secret put` for `UPLOAD_TOKEN`, `READ_TOKEN` and `PUBLISH_TOKEN`. Release keys start with `rel:`, never expire and are hidden from `/logs`. The app's upload token comes from `ZSYNC_LOG_TOKEN` or `logToken` in `~/.android/zsync-release.properties`.

## Build

```
./gradlew testDebugUnitTest assembleRelease
```

Signing reads `ZSYNC_KEYSTORE`, `ZSYNC_KEYSTORE_PASSWORD`, `ZSYNC_KEY_ALIAS` and `ZSYNC_KEY_PASSWORD` from the environment or `~/.android/zsync-release.properties`; without them the build is debug-signed.

CI (`.github/workflows/build.yml`) tests and builds on pushes to `main`, pull requests and tags. A `v*` tag sets the version name, uses run number + 100 as the version code, and publishes a GitHub release with the APK and the matching `CHANGELOG.md` entry.

## Protocol sources

- PTP/IP: CIPA DC-005; [libgphoto2](https://github.com/gphoto/libgphoto2) `camlibs/ptp2`; [airnef](https://github.com/horshack-dpreview/airnef).
- Nikon BLE pairing: [furble](https://github.com/gkoh/furble), [nsg](https://github.com/hurui200320/nsg).
- STA pairing (`0x952B` / `0x935A`), Bonjour and Nikon quirks: [zf-capture-one-helper](https://github.com/open-nikonz/zf-capture-one-helper), [LutCameraPro](https://github.com/laodamanbaout/LutCameraPro-), [Zync](https://github.com/sa1to-asuka/Zync).
- AP identity, LSS BLE, Bluetooth Classic framing and auto-transfer operations: from reading SnapBridge 2.13.3. The LSS crypto is a Kotlin reimplementation of its `libLsSec-jni.so`, tested against captured vectors ([LsSecTest](app/src/test/java/com/z63/sync/LsSecTest.kt)). No Nikon code or binaries are included.

Not affiliated with Nikon. Nikon, Z and SnapBridge are trademarks of Nikon Corporation.

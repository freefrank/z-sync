# Changelog

## [0.9.3] - 2026-12-07

### Fixed
- Bluetooth: a sleeping or switched-off camera is woken first, and the app connects once it is awake. Receiving while off works again.
- Bluetooth mode: asking for Wi-Fi and Bluetooth receive no longer reach for the camera at the same time. A switched-off camera with pictures waiting goes to Bluetooth receive.
- Bluetooth mode: the phone leaves the camera's hotspot when it cannot use it.

### Changed
- When a VPN blocks the camera's Wi-Fi, the 同步 tab says so and asks to exclude Z Sync from the VPN. The app then waits 5 minutes or for 立即重试.
- The log records the camera network, VPNs and the camera's power state.

## [0.9.2] - 2026-12-06

### Changed
- 遥控 tab: the bottom row has three buttons: 构图线, shutter, 定时. 构图线 opens a menu with off, thirds and a golden spiral into each corner. 旋转 is an icon at the top right. The row is 20 dp lower.
- 遥控 tab: active buttons show a yellow icon and label.
- 遥控 tab: landscape live view is centred; an open setting panel moves it up only as far as needed.
- White balance 0x8016 is called 自然光.

### Fixed
- Bluetooth: a camera in deep sleep refuses the first connection while it wakes. The app now tries again, up to three times. The log records why each attempt failed.

## [0.9.1] - 2026-12-06

### Fixed
- Bluetooth mode: an awake camera is no longer taken for one that is off with pictures pending. The app asks for Wi-Fi instead of waiting on Bluetooth receive, and Bluetooth receive starts only when the camera has pictures waiting.

## [0.9.0] - 2026-12-06

### Added
- 同步 tab: a failed connection shows the reason, the number of failed attempts, the time to the next retry and 上传日志.
- 同步 tab: unsaved files are listed with their reasons, with 全部重试 and a link to the 相机 tab. "同步完成" counts unsaved files.
- 同步 tab: switching the connection mode while syncing asks first, then reconnects.
- 相机 tab: separate states for not connected, connecting, reading the card and an empty card; the last listing shows while the camera is away.
- 相机 tab: 没保存 filter.
- 设置: confirmation before 从现在起才算“新照片” and 忘记相机; 重新试多条连接 confirms with a message.

### Changed
- The log moved from the bottom bar to 设置 → 排查问题.
- 设置: text fields save on their own; no 保存 buttons.
- 设置: 缩小副本 is a single choice (不要 / 2MP / 8MP); 原文件 is JPEG/HEIF, RAW, 视频.
- 设置: only the current mode's connection settings show.
- 设置: 日志与记录 split into 排查问题 and 传输记录; shorter labels, fewer explanations.
- 设置: the pairing section shows whether Bluetooth wake-up and receive-while-off are ready.
- 从现在起才算“新照片” needs a connected camera and affects only that camera.
- 相机 tab: the download menu lists only formats the selection has, with counts; filter and selection survive tab switches.
- 遥控 tab: flash and vibration only when the camera took the picture; a refusal stays by the shutter button. Pending downloads are counted during live view.
- 遥控 tab: no spinner when the camera has no live view; no explanation line under setting panels.

### Fixed
- Bluetooth pairing and receive-while-off continue after the permission prompt.
- 相机 tab: thumbnails no longer show the wrong picture after a card swap.
- 相机 tab: large selections no longer search the card list once per file.

## [0.8.1] - 2026-12-06

### Fixed
- Bluetooth mode: when the camera drops its hotspot, the next attempt asks for Wi-Fi over Bluetooth instead of retrying the hotspot.
- 遥控 tab: a refused shutter with 16:9 live view suggests switching the camera from video to photo.

## [0.8.0] - 2026-12-05

### Added
- 遥控 tab: ruler dial for 亮度, ISO, 光圈 and 快门, with haptic ticks (firmer on whole stops). The value is sent when the dial stops; a refused value springs back.
- Log: failed Wi-Fi handshakes record the step and duration; Bluetooth mode notes reuse of a joined hotspot; entering and leaving 遥控 is logged.

### Changed
- 遥控 tab: no top bar. Mode, battery, shots left and last shot sit over the picture; 构图线, spiral corner, 旋转 and 定时 sit by the shutter button. Portrait pictures fill most of the screen.
- 遥控 tab: 构图线 cycles off, thirds, spiral.
- 亮度 shows whole stops without a decimal ("+1").

## [0.7.0] - 2026-12-05

### Added
- 遥控 tab: long-press resets a setting (亮度 ±0, ISO and white balance auto); the ISO list starts with 自动.
- 遥控 tab: golden spiral guide, movable to any corner; replaces the golden-ratio grid.
- 遥控 tab: live view follows the camera's orientation (0xD10E); 旋转 turns it by hand.
- 遥控 tab: hints per setting, reasons for locked settings, 去连接相机 when offline.

### Changed
- 遥控 tab: dark layout with 亮度, ISO, 光圈, 快门, 白平衡; value lists float over the picture. Focus mode hidden; shots left moved by the shutter button.
- 遥控 tab: settings missing from DeviceInfo are still queried; GetVendorCodes and each setting's answer are logged.

## [0.6.0] - 2026-12-05

### Added
- 遥控 tab: shutter speed, aperture, ISO (with auto), exposure compensation, white balance and focus mode, from the camera's offered values. Locked settings are greyed out.
- 遥控 tab: 2, 3, 5 or 10 s self-timer; the shutter button or leaving the tab cancels it.
- 遥控 tab: thirds or golden-ratio grid.

## [0.5.0] - 2026-12-05

### Added
- 遥控 tab: Wi-Fi live view with exposure info, tap to focus and a shutter button. Downloads wait while the tab is open.

### Changed
- The log worker rejects uploads over 1 MB.
- In-app update reads the latest GitHub release and checks the APK's SHA-256.
- CI no longer publishes to the log worker's update service.
- Bluetooth crypto runs in Kotlin; `libLsSec-jni.so` is no longer bundled. Unit tests compare against captured vectors.
- Each Bluetooth link keeps its own authentication state.

## [0.4.0] - 2026-12-04

### Added
- Resized copies for auto sync and manual downloads: 2MP or 8MP JPEG (`NAME_2MP.JPG` / `NAME_8MP.JPG`, 1920 / 3840 px, EXIF kept). From the camera when offered, otherwise shrunk from the JPEG/HEIF; RAW-only shots only from the camera.
- 相机 tab: full-screen preview with swipe, zoom and download; long-press multi-select with 2MP, 8MP, 原片 or RAW download.
- In-app update: checks at startup and on demand, verifies SHA-256, opens the Android installer.
- Update service on the log worker (`POST /release`, `GET /update`, `GET /update/apk`); CI publishes tagged APKs to it.

### Changed
- Auto sync types are a multi-select of 2MP, 8MP, 原片, RAW and 视频 (2MP and 8MP exclusive). Old choices carry over.
- In "new only" scope, a type switched on later applies only to later shots.
- A 2MP picture from Bluetooth and one made over Wi-Fi share one record.
- An interrupted sync resumes after an in-app update.
- GitHub releases carry only the APK, with notes from CHANGELOG.

## [0.3.1] - 2026-11-29

Fixes from a code review, checked by build and unit tests only.

### Fixed
- A busy camera's empty or partial listing no longer drops stored metadata or marks every photo as new; the listing is retried.
- Bluetooth receive: transfers survive the end of the 15-minute scan window; failed sessions back off up to 15 minutes; one refused picture no longer blocks the rest; busy answers are retried; saved pictures are not saved twice; a timed-out reply closes the link.
- Bluetooth mode with the camera away: low-power scans at growing intervals (1 to 15 minutes; any tap scans at once). A camera advertising pending pictures is left to Bluetooth receive for a few rounds.
- Bluetooth receive drops BLE before opening Bluetooth Classic and rewrites the phone's name after each authentication.
- An object the camera refuses to describe (other than busy) is skipped; the refused-scan counter resets per connection.
- "Camera not found" and a switched-off camera no longer upload a log.

### Removed
- Debug test receivers (`LSS_TEST`, `BTC_TEST`), the simulated Bluetooth camera and the `ServeFakeCamera` harness. PTP/IP unit tests remain.

## [0.3.0] - 2026-11-29

Bluetooth is untested on a real camera.

### Added
- Nikon's `libLsSec-jni.so` (SnapBridge 2.13.3, private use) for LSS challenge, session key and Wi-Fi credential decryption.
- Bluetooth mode asks the camera to turn on its hotspot, reads the SSID and password (WPA2/WPA3) and syncs over it.
- Receive while off: pending pictures over Bluetooth Classic (PTP over RFCOMM; StartAutoTransfer, GetAutoTransferList, GetLssImage). 2 MP previews by default (`NAME_2MP.JPG`), originals optional, videos skipped; pictures already synced are only acknowledged.
- Debug build: `LSS_TEST` and `BTC_TEST` broadcasts.

### Changed
- Bluetooth pairing follows SnapBridge's sequence and makes a fresh Classic bond. Pairings from 0.2.x must be redone (nonce word order was wrong).

## [0.2.1] - 2026-11-29

### Changed
- A switched-off camera is no longer an error: the app shows "相机已关机或离开网络，开机后自动继续", checks every 3 seconds and reconnects within seconds of power-on, resuming the unfinished file.
- A refused periodic check no longer ends the session.
- Every camera event is logged.

## [0.2.0] - 2026-11-29

### Changed
- File metadata is kept across connections; later syncs read only new files. A card swap or renumbering triggers a full read.

### Fixed
- Folder-by-folder cards (DCIM/100NIKON) no longer re-read all metadata on every check.
- A busy camera no longer discards cached metadata.
- The idle check no longer shows "reading file list".

### Added
- Log upload to a Cloudflare Worker (`server/log-worker`): manual, after connection errors (at most every 10 minutes) and after crashes. Can be turned off.

## [0.1.0] - 2026-11-28

First release, untested on a real camera.

### Added
- Wi-Fi sync over PTP/IP in hotspot (AP) and router (STA) modes, with Bonjour / subnet-scan discovery and STA pairing.
- Experimental Bluetooth pairing and Classic bond, used to find the camera.
- File types (JPEG, HEIF, RAW, video), new-only or whole-card scope, and a card browser for manual picks.
- New-photo detection from PTP events, GetEvent polling and listing diffs.
- Pipelined transfer, optional parallel links with fallback, resume after a drop, 64-bit partial reads.
- Gallery folder or any folder, date/type subfolders, duplicate skipping, dual-slot copies sent once, no overwrites.
- Retry cap of 3, queue pause when the phone is full, metadata refresh after card swaps.
- Foreground service, wake lock option, battery-optimisation shortcut, start on boot, log export.

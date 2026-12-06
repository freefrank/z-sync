# Changelog

## [Unreleased]

### Added
- 同步 tab: when connecting fails, a card says why in plain words, counts the failed attempts, shows when it retries and offers 上传日志.
- 同步 tab: files that could not be saved are listed with the reason, with 全部重试 and a link to them on the 相机 tab. "同步完成" now says how many files were not saved.
- 同步 tab: switching the connection mode while syncing asks first, then reconnects the new way.
- 相机 tab: tells apart not connected, connecting, reading the card and an empty card; when the camera is away it shows what was read last time.
- 相机 tab: a 没保存 filter for files that failed.
- 设置: confirmations before 从现在起才算“新照片” and 忘记相机; 重新试多条连接 says what it did.

### Changed
- The 日志 tab is gone from the bottom bar: the log opens from 设置 → 排查问题.
- 设置: text fields save on their own; the 保存 buttons are gone.
- 设置: 缩小副本 is one choice (不要 / 2MP / 8MP) next to the 原文件 choices (JPEG/HEIF, RAW, 视频).
- 设置: only the connection settings of the current mode are shown; the others fold away.
- 设置: 日志与记录 is split into 排查问题 and 传输记录; most explanations under options are gone and labels are shorter.
- 设置: the Bluetooth pairing section shows whether Bluetooth wake-up and receive-while-off are ready.
- 从现在起才算“新照片” needs a connected camera and changes only that camera.
- 相机 tab: the download menu lists only the formats the selected files have, with a count per format; filter and selection survive switching tabs.
- 遥控 tab: the shutter flash and vibration come only when the camera took the picture; a refusal stays by the shutter button. Files still waiting to download are counted while live view is on.
- 遥控 tab: when the camera has no live view, the page says so without a spinner.
- 遥控 tab: the one-line explanation under each setting panel is gone.

### Fixed
- Bluetooth pairing and receive-while-off carry on after the permission prompt instead of needing a second tap.
- 相机 tab: thumbnails no longer show the wrong picture after a card swap.
- 相机 tab: downloading a large selection no longer searches the whole card list once per file.

## [0.8.1] - 2026-12-06

### Fixed
- Bluetooth mode: when the phone is still on the camera's hotspot and the camera closes the Wi-Fi connection, the next attempt asks the camera for Wi-Fi over Bluetooth instead of retrying the same hotspot over and over.
- 遥控 tab: when the camera refuses the shutter and live view is 16:9, the message says the camera may be set to video and asks to switch it to photo.

## [0.8.0] - 2026-12-05

### Added
- 遥控 tab: 亮度, ISO, 光圈 and 快门 are set with a ruler dial that ticks on the hand for each value and more firmly on whole stops. The value is sent once the dial stops; a refused value turns the dial back.
- Log: each failed Wi-Fi handshake attempt records the step it was on and how long it took; Bluetooth mode notes when it uses a camera hotspot the phone is already on; opening and leaving the 遥控 tab is logged.

### Changed
- 遥控 tab: the top bar is gone. Mode, battery, shots remaining and the last shot sit over the picture's top edge, and 构图线, the spiral corner, 旋转 and 定时 moved next to the shutter button. The picture is top-aligned and the controls take less height, so a portrait picture fills most of the screen.
- 遥控 tab: 构图线 cycles through off, thirds and spiral with each tap.
- 亮度 shows whole stops without a decimal ("+1" instead of "+1.0"), with the current value in large type.

## [0.7.0] - 2026-12-05

### Added
- 遥控 tab: long-press a setting to put it back (亮度 to ±0, ISO and white balance to auto); the ISO list starts with 自动.
- 遥控 tab: golden spiral guide whose centre can be moved to any corner, replacing the golden-ratio grid.
- 遥控 tab: live view is turned by the orientation the camera reports (0xD10E), with a 旋转 button to turn it by hand.
- 遥控 tab: plain-language hints for each setting, a reason when a setting is locked, and a 去连接相机 button when no camera is connected.

### Changed
- 遥控 tab: dark layout with five settings (亮度, ISO, 光圈, 快门, 白平衡); the value list floats over the picture. Animated value lists, focus box, countdown ring and shutter flash. Focus mode is no longer shown; shots remaining moved next to the shutter button.
- 遥控 tab: each setting is asked for even when the camera leaves it out of DeviceInfo; the vendor property list (GetVendorCodes) and the camera's answer for each setting are logged.

## [0.6.0] - 2026-12-05

### Added
- 遥控 tab: shutter speed, aperture, ISO (with auto ISO), exposure compensation, white balance and focus mode, picked from the values the camera offers. Settings the current exposure mode locks are greyed out.
- 遥控 tab: self-timer of 2, 3, 5 or 10 seconds, cancelled by pressing the shutter button again or leaving the tab.
- 遥控 tab: rule-of-thirds or golden-ratio grid over live view.

## [0.5.0] - 2026-12-05

### Added
- 遥控 tab: live view over Wi-Fi with exposure info, tap to focus, and a shutter button that shoots to the card. New downloads wait while the tab is open.

### Changed
- The log worker refuses log uploads larger than 1 MB.
- In-app update reads this repo's latest GitHub release directly and compares version names; the APK is checked against the SHA-256 digest GitHub lists for it.
- CI no longer publishes tagged APKs to the update service on the log worker.
- Bluetooth authentication, the session key and Wi-Fi credential decryption run in Kotlin. Nikon's `libLsSec-jni.so` is no longer bundled. Unit tests check the Kotlin code against vectors captured from that library.
- Each Bluetooth link keeps its own authentication state.

## [0.4.0] - 2026-12-04

### Added
- Optional resized copies for auto sync and manual downloads: 2MP or 8MP JPEG per shot (`NAME_2MP.JPG` / `NAME_8MP.JPG`, long edge 1920 / 3840 px, shooting EXIF kept). The camera's own resized image is used when it offers one; otherwise the phone shrinks the shot's JPEG/HEIF. A RAW-only shot gets one only when the camera makes it.
- Camera tab: tap a picture for a full-screen preview (swipe between files, pinch or double-tap to zoom) with a download button; long press to select several and download as 2MP, 8MP, 原片 or RAW.
- In-app update: Settings → 版本 checks for a new version at startup and on demand, verifies the APK's SHA-256 and hands it to the Android installer.
- Update service on the log worker (`POST /release`, `GET /update`, `GET /update/apk`); CI publishes each tagged APK to it.

### Changed
- Auto sync file types are a multi-select of 2MP, 8MP, 原片 (JPEG/HEIF), RAW and 视频; 2MP and 8MP exclude each other. Upgrading keeps the old choice (JPEG/HEIF → 原片, RAW → RAW, video → 视频).
- In "new only" scope, a file type switched on later applies only to shots taken after it was switched on.
- A 2MP picture received over Bluetooth and a 2MP copy made over Wi-Fi share one record, so a picture is not saved twice.
- An interrupted sync resumes after an in-app update.
- GitHub releases carry only the APK; SHA256SUMS.txt is no longer attached. Release notes come from the matching CHANGELOG entry.

## [0.3.1] - 2026-11-29

A review of the whole sync path. These fixes come from reading the code and are checked by the build and the unit tests only, not on a camera.

### Fixed
- A busy camera could make a file listing look empty or partial. The app then dropped the stored file metadata (the next check read every file again) and, on the first connection, could treat every photo on the card as new. A refused or partial listing now keeps the stored data, prunes nothing, and is retried while the session stays open.
- Bluetooth receive: a transfer is no longer cut off when the 15-minute scan window ends; failed or empty sessions back off up to 15 minutes instead of waking the camera every 20 seconds; one picture the camera refuses no longer blocks the rest; a busy answer is retried instead of falling back to a slow original; a picture already saved is not saved twice; a timed-out reply closes the link instead of confusing the next request.
- Bluetooth mode while the camera is away: after the first full-power look, the camera is looked for with a low-power scan at growing intervals (1 to 15 minutes; any tap in the app looks again at once). A camera whose advert says it has pictures pending is left to Bluetooth receive for a few rounds before Wi-Fi is asked for anyway.
- Bluetooth receive drops the BLE link before opening Bluetooth Classic and rewrites the phone's name after each authentication, as SnapBridge does.
- An object the camera refuses to describe (other than "busy") is skipped instead of blocking the listing; the refused-scan counter starts over with each connection.
- "Camera not found" and a camera that was switched off no longer upload a log automatically.

### Removed
- The debug-build test receiver (`LSS_TEST`, `BTC_TEST`) with its simulated Bluetooth camera, and the manual `ServeFakeCamera` harness. The PTP/IP unit tests stay; CI runs them.

## [0.3.0] - 2026-11-29

Bluetooth is new and has not been tested against a real camera yet; please upload the log after trying it.

### Added
- Nikon's `libLsSec-jni.so` (from SnapBridge 2.13.3, private use) for the LSS challenge, session key and Wi-Fi credential decryption.
- Bluetooth mode asks the camera over BLE to switch its Wi-Fi hotspot on and reads the SSID and password (WPA2/WPA3), then syncs originals over the hotspot.
- Receive while the camera is off: with "Upload while off" on the camera, a switched-off camera's pending pictures come over Bluetooth Classic (PTP over RFCOMM with Nikon's framing, StartAutoTransfer / GetAutoTransferList / GetLssImage). 2 MP previews by default (`NAME_2MP.JPG`), originals optional; videos skipped; pictures already synced over Wi-Fi are only acknowledged.
- Debug build: `LSS_TEST` and `BTC_TEST` broadcasts run the crypto and a whole Bluetooth session against the camera side of the same library.

### Changed
- Bluetooth pairing follows SnapBridge: 8-byte device id, client name, server name, model, serial, feature bits, then a fresh Classic bond (an old one, such as SnapBridge's, is removed). Pairing from 0.2.x must be redone; the earlier reimplemented handshake had the nonce words in the wrong order.

## [0.2.1] - 2026-11-29

### Changed
- Switching the camera off is no longer reported as a connection error. The app shows "相机已关机或离开网络，开机后自动继续", checks every 3 seconds whether the camera is back (its PTP/IP port in router mode, its hotspot in hotspot mode), and reconnects within seconds of power-on; an unfinished file resumes.
- A periodic check the camera refuses no longer ends the session.
- Every camera event is written to the log, to find out what a body sends before it powers down.

## [0.2.0] - 2026-11-29

### Changed
- File metadata is kept across connections. After the first sync, a reconnect or a new shot only reads the files the camera did not have before, instead of every file on the card. A few stored entries are checked against the camera on each connect; a card swap or renumbering triggers a full read.

### Fixed
- Cards that are listed folder by folder (DCIM/100NIKON, as Nikon bodies do) re-read every file's metadata on every check, including the 15-second idle check and each new shot.
- A busy camera no longer discards cached metadata; the busy file is retried a little later.
- The idle check no longer flips the status to "reading file list".

### Added
- Log upload to a Cloudflare Worker (`server/log-worker`): "上传日志" on the Log tab, and automatic upload after connection errors (at most every 10 minutes) and after a crash. Can be turned off in Settings.

## [0.1.0] - 2026-11-28

First release. Not yet tested against a real camera; please report results with an exported log.

### Added
- Wi-Fi sync over PTP/IP in camera-hotspot (AP) and same-router (STA) modes, with Bonjour / subnet-scan discovery and Nikon's 4-digit STA pairing.
- Experimental Bluetooth mode: Nikon BLE pairing handshake and Classic bond, used to detect the camera before connecting over its hotspot.
- File type multi-select (JPEG, HEIF, RAW, video), "new shots only" or whole card, and a card browser with thumbnails for manual picks.
- New-photo detection from PTP events, Nikon GetEvent polling and periodic listing diffs.
- Pipelined transfer (separate network and storage threads), optional parallel PTP/IP links with per-camera fallback, resume after a dropped link, 64-bit partial reads.
- Destination: gallery folder (non-media files go to `Download/`) or any picked folder, optional date/type subfolders; duplicate skipping by history and by same-name, same-size files; identical dual-slot copies transferred once; never overwrites a different file with the same name.
- Per-file retry cap (3), queue pause when the phone is full, metadata refresh after card swaps.
- Foreground service that survives the UI and resumes after the system kills the process; WakeLock / Wi-Fi lock option (held only while connected), battery-optimization shortcut, start on boot, exportable log.

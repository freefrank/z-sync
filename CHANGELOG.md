# Changelog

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

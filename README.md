# Z Sync

[中文说明](README.zh-CN.md)

An Android app that syncs photos from Nikon Z cameras (built for the Z6III) to the phone, as a replacement for SnapBridge's transfer feature. It focuses on what SnapBridge does badly: picking up new shots in station (router) mode, staying alive in the background, and resuming an interrupted transfer instead of starting over.

> **Status:** not yet tested against a real camera. The protocol code follows open-source Nikon implementations and a static read of SnapBridge 2.13.3. It passes JVM tests against a fake PTP/IP camera and an end-to-end run on an Android 14 emulator. Please export the log (Log tab) and open an issue if something fails with your body or firmware.

## Features

- **Three ways to connect**
  - **Camera hotspot (AP):** the camera is the Wi-Fi access point. The app can join it for you (saved SSID and password, one system prompt), or use the hotspot you already joined. Sockets are bound to that network even though it has no internet.
  - **Same router (STA):** finds the camera by saved IP, Bonjour `_ptp._tcp`, or a scan of port 15740 on the subnet. Handles Nikon's first-connection pairing: the app shows the 4-digit code, you compare it with the camera, then the app reconnects on its own.
  - **Bluetooth (experimental):** speaks SnapBridge's LSS protocol through Nikon's own `libLsSec` (bundled, see [Limits](#limits)). Over BLE the app asks the camera to switch its Wi-Fi hotspot on and reads the SSID and password, so originals then move over the hotspot without touching the camera menu.
- **Receive while the camera is off (experimental).** With the camera's "Upload while off" on, a switched-off camera advertises that it has pictures; the app connects over BLE, opens the Bluetooth Classic link, and fetches each picture from the camera's transfer list: a 2 MP preview (saved as `NAME_2MP.JPG`) or, if chosen, the original (slow over Bluetooth). Videos are skipped. Pictures already synced over Wi-Fi are only acknowledged, so the camera clears them.
- **Pick file types**, one or more: JPEG, HEIF (`.HIF`), RAW (`.NEF`/`.NRW`), video.
- **Scope:** only new shots (taken after the first connection to that camera), or the whole card. You can also browse the card with thumbnails and download a hand-picked selection.
- **New photos arrive on their own.** Three layers: PTP ObjectAdded events, Nikon GetEvent polling, and a periodic listing diff that also keeps the session alive.
- **Fast Wi-Fi transfer.** Network reads and storage writes run on separate threads (1 MiB chunks, double-buffered). Optionally up to 4 parallel PTP/IP links: if the camera refuses an extra link, the app remembers that body's limit and falls back. A refused link never touches the main one.
- **Resume.** A dropped link reconnects with backoff and continues the file from the last written byte (`GetPartialObject`, or Nikon `0x9431` for files over 4 GiB or bodies that refuse the standard op).
- **Destination:** the system gallery (`Pictures/<folder>`, no storage permission needed) or any folder you pick (SD card, USB drive). Optional subfolders by shooting date and by type.
- **Skips duplicates.** A local record of transferred files, plus a same-name, same-size check at the destination, so clearing the record does not re-download everything. (After a reinstall the gallery check cannot see the old files, because Android only shows an app the media files it created; a custom folder keeps working.) Identical copies on both card slots are transferred once, and a different photo with a reused name is saved under a new name, never overwritten.
- **Gives up politely.** A file that fails three times is paused until you pick it again on the Camera tab; a full phone stops the queue instead of looping.
- **Incremental listing.** File metadata is stored per camera. After the first sync, reconnecting or shooting a new photo reads only the new files. Each connect spot-checks a few stored entries against the camera, and a swapped or renumbered card is read again in full.
- **Background.** A foreground service (`connectedDevice|dataSync`) that keeps running when the app is swiped away. Optional WakeLock and high-performance Wi-Fi lock (held only while a camera is connected), a battery-optimization shortcut, and start on boot. The UI only observes the service, so reopening the app attaches to the running transfer instead of restarting it.

## Camera setup (Z6III)

| Mode | On the camera |
|---|---|
| Hotspot | Network menu → Connect to smart device → Wi-Fi connection → establish. Note the SSID and password and enter them in Settings, or join the network in Android's Wi-Fi settings. |
| Router | Network menu → Connect to computer → Network settings → Create profile → join the same router as the phone. On first connect, compare the code in the app with the one on the camera. |
| Bluetooth | Network menu → Connect to smart device → Pairing (Bluetooth) → Start, then tap "开始蓝牙配对" in Settings and confirm Android's Bluetooth pairing prompt. For receiving while off, also turn on Connect to smart device → Upload while off, and "相机关机后经蓝牙接收照片" in the app. Force-stop SnapBridge: it listens on the same Bluetooth service. |

## Install

Download the APK from [Releases](../../releases). Android 10 (API 29) or later.

## Limits

- **Bluetooth is untested against a real camera.** The LSS crypto was checked against the camera side of the same native library, and the Bluetooth Classic session against a simulated camera. The GATT conversation, the RFCOMM framing and who dials whom have not met a Z6III yet. Bluetooth pairing from 0.2.x must be redone (the old handshake was a reimplementation with the nonce words in the wrong order).
- **`libLsSec-jni.so` is Nikon's library**, copied from SnapBridge 2.13.3 for private use. It does the challenge, the session key and the decryption of the Wi-Fi credentials.
- **The Wi-Fi link ends when the camera is switched off.** Z Sync waits and reconnects a few seconds after the camera is switched on again; with Bluetooth receive on, pictures still pending at power-off come over Bluetooth.
- Hotspot mode uses the same client identity SnapBridge presents (`00112233-4455-6677-8899-AABBCCDDEEFF`, "Android Device"). Router mode uses a per-install identity that the camera pairs with. Clearing app data means pairing again.
- Store HIF in the gallery and the extension becomes `.HEIC` (same format), because Android's media store only keeps extensions it knows. Files the gallery cannot hold (such as N-RAW `.NEV`) go to `Download/<folder>`. To keep everything together with original names, pick a custom folder.

## Log upload

The Log tab can send the log to a small Cloudflare Worker (`server/log-worker`, KV storage, kept 30 days). The app also uploads on its own after a connection error (at most every 10 minutes) and after a crash; turn this off in Settings. The upload token is compiled in from `ZSYNC_LOG_TOKEN` (or `logToken` in `~/.android/zsync-release.properties`); reading logs needs a separate token:

```
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs
curl -H "Authorization: Bearer $READ_TOKEN" https://zsync.zkx.ca/logs/<key>
```

Deploy with `npx wrangler deploy` in `server/log-worker`, then set the secrets `UPLOAD_TOKEN` and `READ_TOKEN`.

## Build

```
./gradlew testDebugUnitTest assembleRelease
```

Release signing reads `ZSYNC_KEYSTORE`, `ZSYNC_KEYSTORE_PASSWORD`, `ZSYNC_KEY_ALIAS` and `ZSYNC_KEY_PASSWORD` from the environment, or `~/.android/zsync-release.properties`. Without them the release build is debug-signed. CI (`.github/workflows/build.yml`) builds on every push and publishes a GitHub release for `v*` tags.

`ServeFakeCamera` (a JVM test, skipped by default) serves a fake camera on port 15740 for manual end-to-end runs: `FAKECAM_SERVE=1 ./gradlew testDebugUnitTest --tests '*ServeFakeCamera*' --rerun`.

## Protocol sources

- PTP/IP framing: CIPA DC-005; [libgphoto2](https://github.com/gphoto/libgphoto2) `camlibs/ptp2`; [airnef](https://github.com/horshack-dpreview/airnef)
- Nikon BLE pairing: [furble](https://github.com/gkoh/furble), [nsg](https://github.com/hurui200320/nsg)
- STA pairing (`0x952B` / `0x935A`), Bonjour discovery and Nikon quirks: [zf-capture-one-helper](https://github.com/open-nikonz/zf-capture-one-helper), [LutCameraPro](https://github.com/laodamanbaout/LutCameraPro-), [Zync](https://github.com/sa1to-asuka/Zync)
- The AP identity, the LSS BLE protocol, the Bluetooth Classic framing and the auto-transfer operations come from reading SnapBridge 2.13.3. Nikon's `libLsSec-jni.so` from that APK is bundled; no other Nikon code is included.

Not affiliated with Nikon. Nikon, Z and SnapBridge are trademarks of Nikon Corporation.

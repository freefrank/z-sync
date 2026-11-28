# Changelog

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

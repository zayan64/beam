# Beam

Fast, lightweight, offline peer-to-peer file transfer app for **Android 7.0+ (`minSdk 24`)**. Built with pure Kotlin, Jetpack Compose, Material 3, Android Wi-Fi Direct (`WifiP2pManager`), and tuned raw TCP sockets—no router, no internet, no accounts, no ads, and no cloud relays.

## Features

### Transfer & Speed
- **True Offline Wi-Fi Direct:** Creates a direct device-to-device P2P link (`192.168.49.1` Group Owner) with zero internet or router required. Includes a manual IP fallback for devices on the same Wi-Fi network.
- **Tuned Raw TCP Engine (`BM\x04`):** Streams files back-to-back on port `48210` with `TCP_NODELAY`, **4 MB socket buffers**, a reusable **1 MB I/O buffer**, and zero HTTP/JSON overhead.
- **Single-Channel Concurrency (SCC):** Matches the Wi-Fi Direct group operating frequency to the connected router's channel on Android 10+ (falling back automatically to `GROUP_OWNER_BAND_5GHZ`, then the system default) to avoid radio channel-hopping.
- **Max-Performance Radio Locks:** Holds `WIFI_MODE_FULL_LOW_LATENCY` (API 29+, `WIFI_MODE_FULL_HIGH_PERF` on API 24–28), a timed `PARTIAL_WAKE_LOCK`, and `FLAG_KEEP_SCREEN_ON` during active transfers.

### Smart Resume & Storage Protection
- **Zero-Copy Resume:** Streams directly into `Downloads/Beam` (`MediaStore.Downloads` with `IS_PENDING = 1` tracked in `SharedPreferences` on Android 10+; `.part` files on Android 7–9) and resumes seamlessly from the last byte written.
- **Instant Finish + Inline SHA-256:** Hashes streamed bytes inline in RAM with SHA-256 (`0` extra disk reads) and runs `IS_PENDING = 0` / `MediaScannerConnection` finalization asynchronously in the background so transfers complete without a post-transfer freeze.
- **Per-File 100 MB Storage Reserve:** Exchanges available `StatFs` storage during the `BM\x04` handshake, shows live free space on both devices, and checks remaining bytes needed (`fileSize - existingOffset`) against a **100 MB safety buffer** before each file. Files that won't fit are skipped immediately (`-1L`), labeled `(No space)`, and subtracted from `totalBytes` so progress and ETA still finish cleanly at 100%.

### File Selection, UI & Reliability
- **Clean Pickers & Share Sheet:** Native **Media** (`PickMultipleVisualMedia`), **Files** (`OpenMultipleDocuments`), and **Folder** (`OpenDocumentTree`) pickers plus Android Share Sheet support (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) and a removable file queue with type badges.
- **Live Network Diagnostics:** Displays a compact band pill during transfers on Android 10+ (`P2P: 5 GHz`, `P2P: 2.4 GHz`, or a channel-mismatch warning when your router is on a different frequency) plus a 1-tap **Pause Wi-Fi** pill (`Settings.Panel.ACTION_WIFI`) when connected to a 2.4 GHz router.
- **Background Protection:** Runs transfers inside a `dataSync` foreground service (`TransferService`) with live `MB/s` notification progress, non-blocking `POST_NOTIFICATIONS` request on Android 13+, and `Service.onTimeout()` handling for Android 14/15.
- **Connection Hardening:** Includes a 6-second retry loop for `EHOSTUNREACH` / ARP delays, an `AtomicBoolean` single-flight concurrency guard preventing overlapping send/receive sessions, a **Retry Transfer** button on errors, and tap-to-open **Recent** items.
- **OLED Dark UI & Tiny APK:** Material 3 dark theme (`#0F1115`) with tabular numerals (`tnum`) for jitter-free speed/ETA readouts. R8-minified universal release APK (`arm64-v8a` + `armeabi-v7a`) is typically **~2–3.5 MB**.

## Real-World Performance

In offline Wi-Fi Direct testing (sending a **959.6 MB** video file to a **Lenovo Tab M11**, Wi-Fi 5 1×1, theoretical PHY ceiling 433.3 Mbps / ~54.2 MB/s), Beam reached an observed peak readout of **44.0 MB/s** (~352–369 Mbps) with **~11s left at 464.0 MB transferred**.

Actual speeds depend on each device's Wi-Fi hardware (1×1 vs. 2×2 / Wi-Fi 6), band (5 GHz vs. 2.4 GHz), distance, router concurrency, and storage speed.

## Download & Verify

Download the latest signed universal APK (`arm64-v8a` + `armeabi-v7a`) and its `.sha256` checksum from Releases:
https://github.com/zayan64/beam/releases

Verify a downloaded APK with:

    sha256sum -c beam-v2.7.6-universal.apk.sha256

All releases are signed with a persistent release keystore and auto-increment `versionCode` so updates install cleanly over older builds. Both devices must run **`v2.6.0+`** (`BM\x04` protocol).

## How to Use

1. **Receiver:** Open **Beam** and tap **Receive** (grant Nearby Wi-Fi / Location / Storage permissions when prompted). Beam opens a Wi-Fi Direct group and displays your available free space.
2. **Sender:** Open **Beam**, tap **Send**, pick **Media**, **Files**, or **Folder** (or share directly from another app to **Beam**), tap **Find Devices**, and select the receiver. Transfer starts automatically once connected.
3. Received files are saved to **`Downloads/Beam`**.

## Architecture

| Component | Implementation |
| --- | --- |
| Language & UI | Kotlin 2.0.21, Jetpack Compose, Material 3 |
| Discovery & Link | Android Wi-Fi Direct (`WifiP2pManager` + SCC frequency matching) |
| Transport | Raw TCP (`ServerSocket` / `Socket`, port `48210`, 4 MB buffers, `TCP_NODELAY`) |
| Protocol | Binary `BM\x04` framing, free-space handshake, `-1L` per-file skip, resume offsets |
| Integrity | Inline streaming SHA-256 verification (prefix skipped on resume to avoid eMMC stalls) |
| Storage | `MediaStore.Downloads` (Android 10+), `Downloads/Beam` + `MediaScannerConnection` (Android 7–9) |
| Background | `dataSync` foreground service (`TransferService`), `WifiLock`, `PARTIAL_WAKE_LOCK`, `onTimeout()` |
| Compatibility | `minSdk 24` (Android 7.0) to `targetSdk 35` (Android 15), `arm64-v8a` + `armeabi-v7a` |
| CI/CD | GitHub Actions signed release builds + `.sha256` checksums |

## Security & Privacy

- `allowBackup="false"`, `fullBackupContent="false"`, strict `data_extraction_rules.xml`, and `usesCleartextTraffic="false"`
- Non-exported dynamic broadcast receivers and foreground service (`RECEIVER_NOT_EXPORTED` on Android 13+)
- Strict header/filename bounds checks and path-traversal sanitization (`sanitizeName`)
- Zero analytics, tracking, accounts, or internet servers

## Known Limitations

- **Android-only:** No built-in PC or iPhone receiver yet.
- **Single-radio physics:** On 1×1 Wi-Fi devices connected to a 2.4 GHz router, speed is limited by 2.4 GHz airtime unless you disconnect from the router (use the 1-tap **Pause Wi-Fi** pill during large transfers).
- **Resumed-file SHA-256:** Fresh transfers verify the entire file; resumed transfers verify only the newly streamed bytes (`resumeOffset` to EOF) to avoid slow full-file eMMC re-reads.
- **Manual LAN fallback:** Uses unencrypted raw TCP without TLS (Wi-Fi Direct transfers are encrypted at the WPA2 P2P link layer).

## Automated Builds (GitHub Actions)

Add these four repository secrets under **Settings → Secrets and variables → Actions**:

- `KEYSTORE_BASE64` — base64-encoded release `.jks` keystore
- `KEYSTORE_PASSWORD` — keystore password
- `KEY_ALIAS` — key alias
- `KEY_PASSWORD` — key password

Push to `main` for a signed CI artifact, or push a `v*` tag (e.g., `v2.7.6`) to publish a signed GitHub Release with generated release notes and a `.sha256` checksum.

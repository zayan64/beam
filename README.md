# Beam

Fast, lightweight, offline peer-to-peer file transfer app for **Android 7.0+ (`minSdk 24`)**. Built with pure Kotlin, Jetpack Compose, Material 3, Android Wi-Fi Direct (`WifiP2pManager`), and tuned raw TCP sockets—no router, no internet, no mobile data, no accounts, and no ads.

## Highlights

- **True Offline Transfers (Wi-Fi Direct):** Creates a direct radio-to-radio Wi-Fi P2P link between devices (`192.168.49.1` Group Owner) with zero internet or router required. Includes an optional manual IP fallback for shared Wi-Fi networks.
- **Tuned High-Speed Engine:** Streams files back-to-back over a single raw TCP connection with `TCP_NODELAY`, **4 MB socket buffers**, and a reusable **1 MB I/O buffer**—no HTTP, JSON, or unnecessary compression overhead.
- **Auto Wi-Fi Handling:** Silently enables Wi-Fi on Android 7–9 and opens Android's native in-app Wi-Fi panel (`Settings.Panel.ACTION_WIFI`) on Android 10+ when Wi-Fi is off.
- **Verified Integrity:** Computes and verifies a **SHA-256 checksum** per file before finalizing writes. Interrupted or failed transfers clean up partial files automatically so no orphaned pending files remain.
- **Tiny Footprint:** R8-minified and resource-shrunk release APK supporting both **`arm64-v8a`** and **`armeabi-v7a`**, typically around **2–3.5 MB** with zero heavy native dependencies.
- **Wide Compatibility:** Runs from **Android 7.0 (`API 24`)** onward with proper legacy `Downloads/Beam` saving (`MediaScannerConnection`), `WifiLock` version fallbacks, adaptive vector icons (Android 8+), and PNG fallback icons (Android 7.0–7.1).
- **Minimal Dark UI:** OLED-friendly Material 3 interface (`#0F1115` background) with tabular numerals (`tnum`) for jitter-free live speed (`MB/s`) and ETA readouts.
- **Hardened & Minimal Permissions:** `allowBackup="false"`, `fullBackupContent="false"`, strict `data_extraction_rules`, `usesCleartextTraffic="false"`, non-exported dynamic receivers, strict frame bounds checks, and filename sanitization.

## Observed Performance

In real-world offline Wi-Fi Direct testing (sending a **959.6 MB** video file to a **Lenovo Tab M11**, Wi-Fi 5 1×1, theoretical PHY ceiling 433.3 Mbps / ~54.2 MB/s), Beam reached an observed peak transfer readout of **44.0 MB/s** (~352–369 Mbps) with **~11 seconds remaining at 464.0 MB transferred**.

Actual sustained speeds vary by device Wi-Fi hardware (1×1 vs. 2×2 / Wi-Fi 6), negotiated band (5 GHz vs. 2.4 GHz), distance, and storage speed.

## Download & Verify

Download the latest signed release APK and its `.sha256` checksum from Releases:
https://github.com/zayan64/beam/releases

Every release is signed with a persistent release keystore and auto-increments `versionCode` so new versions install cleanly over older ones. To verify a download:

    sha256sum -c beam-v2.1.0-arm64.apk.sha256

## How to Use

1. **Receiver:** Open **Beam** and tap **Receive** (allow Nearby Wi-Fi / Location permission if prompted). Beam starts a Wi-Fi Direct group and waits for incoming files.
2. **Sender:** Open **Beam**, tap **Send**, choose one or more files, tap **Find Devices**, and tap the receiver's name. Transfer starts automatically once connected.
3. Received files are saved directly to **`Downloads/Beam`**.

## Architecture

| Component | Implementation |
| --- | --- |
| Language & UI | Kotlin 2.0, Jetpack Compose, Material 3 |
| Peer Discovery & Link | Android Wi-Fi Direct (`WifiP2pManager`) |
| Transport | Raw TCP (`ServerSocket` / `Socket`, 4 MB buffers, `tcpNoDelay`) |
| Integrity | Per-file SHA-256 verification before commit |
| Storage | `MediaStore.Downloads` (Android 10+), `Downloads/Beam` + `MediaScannerConnection` (Android 7–9) |
| ABIs & Build | `arm64-v8a` + `armeabi-v7a`, `minSdk 24`, `targetSdk 35`, R8 shrinking |
| CI/CD | GitHub Actions signed release builds + `.sha256` checksums |

## Automated Builds (GitHub Actions)

Configure these four repository secrets under **Settings → Secrets and variables → Actions**:

- `KEYSTORE_BASE64` — base64-encoded release `.jks` keystore
- `KEYSTORE_PASSWORD` — keystore password
- `KEY_ALIAS` — key alias
- `KEY_PASSWORD` — key password

Push to `main` for a signed CI artifact, or push a `v*` tag (for example `v2.1.0`) to publish a signed GitHub Release with release notes and SHA-256 checksum.

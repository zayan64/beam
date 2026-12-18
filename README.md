# Beam

Fast, minimal, offline peer-to-peer file transfer app for Android (`arm64-v8a`). Built with Kotlin, Jetpack Compose, Material 3, and raw TCP sockets—no accounts, no cloud, no ads, and no mobile data needed.

## Features

- Direct raw TCP streaming with `TCP_NODELAY`, 4 MB socket buffers, and a reusable 1 MB I/O buffer.
- One-tap Direct Hotspot (`LocalOnlyHotspot`) for router-free transfers.
- QR pairing with ZXing and Google Play services Code Scanner (no camera permission needed).
- Saves received files to `Downloads/Beam` via `MediaStore`.
- Holds a low-latency `WifiLock` and partial `WakeLock` during active transfers.
- OLED dark Material 3 UI with tabular numerals for jitter-free speed and ETA.
- Consistently signed, auto-versioned release APKs built on GitHub Actions.

## Requirements

- Android 10+ (`minSdk 29`), `arm64-v8a` device
- Same Wi-Fi network (5 GHz recommended) or built-in Direct Hotspot mode

## Download

Grab the latest signed `beam-v*-arm64.apk` and its `.sha256` checksum from Releases: [https://github.com/zayan64/beam/releases](https://github.com/zayan64/beam/releases)

Verify with: `sha256sum -c beam-v1.2.0-arm64.apk.sha256`

## Usage

1. **Receiver:** Open Beam, tap **Receive** (optionally enable **Direct Hotspot**), and show the QR code.
2. **Sender:** Open Beam, tap **Send**, pick files, scan the QR code (or enter IP/Port/PIN), and tap **Start Transfer**.
3. Received files appear in `Downloads/Beam`.

## CI Signing Secrets

Set `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` under repository Settings → Secrets and variables → Actions. Push to `main` for artifact builds, or push a `v*` tag to publish a GitHub Release automatically.

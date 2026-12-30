# NEXUS

NEXUS connects a Windows desktop app and an Android companion device over the local network for seamless device discovery and bidirectional clipboard synchronization.

## Current Milestone

- Automatic bidirectional plain-text clipboard synchronization (Windows ↔ Android).
- Local network discovery via mDNS (`_nexus._tcp.`) and framed TCP transport.
- Android lifecycle-managed foreground service (`connectedDevice`) with an ongoing silent notification, background monitoring on Android 9 (API 28), battery-aware screen/network handling, and a retained window-focus fallback.
- Deduplication and bidirectional echo suppression on both platforms.

## Repository Structure

```text
nexus-monorepo/
├── .gitattributes    # Line-ending rules (LF for gradlew/*.sh, CRLF for *.bat/*.cmd)
├── .gitignore        # Shared cross-platform ignores (OS, IDE, backups, secrets)
├── README.md         # Unified project overview and build/test guide
├── windows/          # Windows desktop app (Tauri 2 + React + TypeScript + Rust)
└── android/          # Android companion app (Kotlin + Jetpack Compose)
```

Each subproject retains its own nested `.gitignore` files and builds independently.

## Shared Network Protocol

- **Discovery:** mDNS / DNS-SD service type `_nexus._tcp.`
  - Android advertises as `NEXUS-ANDROID` on an ephemeral TCP port (`ServerSocket(0)`), with TXT records `app=NEXUS` and `version=0.1.0`.
  - Windows listens on TCP port `47621` and browses `_nexus._tcp.local.`.
- **Commands (newline-terminated UTF-8 headers):**
  - `NEXUS_PING` → `NEXUS_PONG`
  - `NEXUS_TEST` → `NEXUS_TEST_ACK`
  - `NEXUS_CLIPBOARD <byte_length>\n<utf8_payload>` → `NEXUS_OK` (or `NEXUS_ERROR <code>`)

## Windows Desktop (`windows/`)

### Prerequisites
- Node.js + npm
- Rust toolchain (Cargo) with Tauri 2 Windows build prerequisites

### Build & Test
```powershell
cd windows
npm ci
npm run build
cd src-tauri
cargo test
```

To run the desktop app in development or package it:
```powershell
cd windows
npm run tauri dev
# or
npm run tauri build
```

## Android Companion (`android/`)

### Prerequisites
- Android Studio or Android SDK with a matching JDK (Gradle wrapper included)
- Local `android/local.properties` pointing to your SDK (`sdk.dir=...`) — gitignored and generated automatically when opening `android/` in Android Studio

### Build & Test
```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug
```

Debug APK output: `android/app/build/outputs/apk/debug/app-debug.apk`.

### Android Platform Notes
- **Android 9 (API 28):** `ClipboardManager.addPrimaryClipChangedListener` and `getPrimaryClip()` work inside the `NexusSyncService` foreground service while the activity is backgrounded, with a visible ongoing notification and a **Stop** action.
- **Android 10+ (API 29+):** The OS blocks background clipboard reads for non-IME apps; incoming Windows → Android updates still run in the background, while Android → Windows sends rely on the retained window-focus fallback.
- **Battery reliability on Samsung One UI:** Exclude NEXUS from battery optimization / Sleeping apps if you want uninterrupted long-running background sync. No accessibility services, polling loops, or WakeLocks are used.

## Consolidated Git History

This repository preserves the full independent commit histories of both original repositories via `git subtree add` (without `--squash`):

- **Windows root commit:** `4582449` (`chore: checkpoint working bidirectional clipboard sync`)
- **Android root commit:** `4124f62` (`feat: checkpoint automatic background clipboard sync`)

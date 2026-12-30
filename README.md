# NEXUS

A local-network device ecosystem connecting a Windows desktop app and an Android companion device for automatic device discovery and bidirectional plain-text clipboard synchronization—without cloud relays or accounts.

---

## Vision & Goals

NEXUS aims to provide a lightweight, local-first continuity layer across personal devices on the same Wi-Fi network or mobile hotspot.

- **Local-first by design:** Devices discover each other and exchange data directly over the LAN with no intermediary cloud servers.
- **Zero-friction clipboard continuity:** Copying text on one device makes it available on the other with built-in deduplication and echo suppression.
- **Transparent and battery-conscious background operation:** Uses an explicit, user-controllable Android foreground service with a visible notification and no accessibility services, hidden monitoring, or WakeLocks on Android. Clipboard monitoring is event-driven where OS restrictions permit it, while connectivity monitoring uses scheduled heartbeat and discovery checks.
- **Independently buildable cross-platform monorepo:** Windows and Android projects live together with shared protocol conventions while building and testing independently.

---

## Current Implemented Features

The features below are verified against the current source code in `windows/` and `android/`:

### Shared
- **Automatic LAN discovery:** mDNS / DNS-SD advertisement and browsing under `_nexus._tcp.`.
- **Bidirectional plain-text clipboard sync:** UTF-8 text transfers directly over framed TCP sockets with explicit acknowledgements and error codes.
- **Deduplication & bidirectional echo suppression:** Prevents duplicate sends and Windows ↔ Android feedback loops.
- **Disconnect & reconnect handling:** Detects lost peers, pauses active traffic while offline, refreshes discovery/registration on network changes, and resumes sync automatically.

### Windows Desktop (`windows/`)
- **mDNS registration and browsing** via `mdns-sd`, filtering loopback, link-local, and unspecified addresses while ranking preferred cached endpoints and private non-gateway IPv4 addresses ahead of IPv6 fallbacks.
- **TCP server on port `47621`** (`0.0.0.0:47621`) handling `NEXUS_PING` and `NEXUS_CLIPBOARD` requests, backed by a bounded 16-item FIFO queue (`MAX_CLIPBOARD_QUEUE = 16`).
- **Automatic connectivity verification** every 5 seconds via `NEXUS_TEST` (plus 3-second peer/system refresh and manual trigger on the **Devices** page).
- **Clipboard monitoring toggle** (enabled by default) with 1-second local change detection, 500 ms remote queue polling, and 3-second retry backoff on send failures.
- **Optional ADB diagnostics** via `adb devices -l` on the **Devices** page (independent of Wi-Fi sync).
- **Clipboard view** with manual read/write actions and status feedback.

### Android Companion (`android/`)
- **Lifecycle-managed foreground service (`NexusSyncService`)** using `START_STICKY` and `foregroundServiceType="connectedDevice"`, surviving activity backgrounding, rotation, and task swipe (`onTaskRemoved`).
- **Ongoing silent notification** (`IMPORTANCE_LOW`, updated only when connection state changes) showing live connection status, opening the app on tap, and providing a **Stop** action (`ACTION_STOP`).
- **Event-driven clipboard monitoring** via `ClipboardManager.OnPrimaryClipChangedListener` where OS restrictions permit it (automatic in the background on Android 9 / API 28 and lower; focus-gated on Android 10+).
- **Retained window-focus safety fallback** (`ViewTreeObserver.OnWindowFocusChangeListener`) routed through the same `ClipboardSyncCoordinator` state machine (also serves as the send path on Android 10+).
- **Scheduled, battery-aware connectivity monitoring:** Uses scheduled heartbeat and discovery checks that pause when the screen turns off (`ACTION_SCREEN_OFF`) or Wi-Fi drops, releases `WifiManager.MulticastLock` when connected in the background or idle, relaxes heartbeat interval (`5 s` foreground → `20 s` background), and uses bounded background discovery bursts (`10 s` window with `20 s` / `40 s` / `60 s` backoff).
- **In-app controls:** Background sync toggle on the **Clipboard** and **Settings** tabs (persisted in `SharedPreferences`), live sync status, and a read-only battery optimization indicator with a shortcut to Android system battery optimization settings.
- **Hotspot-aware network tracking:** Uses `ConnectivityManager.NetworkCallback` for `TRANSPORT_WIFI` with a fallback interface scan (`wlan`, `swlan`, `ap`, `softap`) for mobile hotspot topologies.

---

## Technology Stacks

### Windows Desktop (`windows/`)
- **Desktop shell:** Tauri 2 (`tauri`, `tauri-plugin-clipboard-manager`, `tauri-plugin-opener`)
- **Backend:** Rust (edition 2024), `mdns-sd` (`0.23.1`), `serde`, `serde_json`, standard `std::net` TCP sockets
- **Frontend:** React (`19.1.0`), TypeScript (`~6.0.3`), Vite (`8.0.16`)

### Android Companion (`android/`)
- **Language & UI:** Kotlin (`2.2.10`), Jetpack Compose (BOM `2026.02.01`), Material 3
- **Platform SDK:** `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`, Java 11 bytecode target
- **AndroidX:** `core-ktx` (`1.10.1`), `lifecycle-runtime-ktx` (`2.6.1`), `activity-compose` (`1.8.0`)
- **Build & Test:** Android Gradle Plugin (`9.5.3`), Gradle Wrapper (`9.6.0`), JUnit (`4.13.2`)

---

## High-Level System Architecture

```mermaid
flowchart LR
    subgraph Windows["Windows Desktop (Tauri 2)"]
        UI["React UI (App.tsx)<br/>Clipboard Poller & Queue Consumer"]
        Rust["Rust Backend (lib.rs)<br/>mDNS Daemon + TCP Server :47621"]
        UI <-->|"Tauri IPC commands"| Rust
    end

    subgraph Android["Android Companion"]
        Activity["MainActivity (Compose UI)<br/>Focus Fallback + Service Controls"]
        Service["NexusSyncService<br/>Foreground Service (connectedDevice)"]
        Coord["ClipboardSyncCoordinator<br/>Dedup, Echo Suppression & Power Policy"]
        Proto["NexusProtocol<br/>Framing & Socket Helpers"]
        Activity <-->|"LocalBinder + Snapshots"| Service
        Service --> Coord
        Service --> Proto
    end

    Rust <-->|"mDNS (_nexus._tcp.)<br/>Discovery & Registration"| Service
    Rust <-->|"TCP (Port 47621 / Ephemeral Port)<br/>PING, TEST, CLIPBOARD"| Proto
```

### Key Android Components
- **`NexusSyncService.kt`:** Owns the `ServerSocket(0)`, `NsdManager` registration/discovery, `ConnectivityManager.NetworkCallback`, `MulticastLock`, screen-state `BroadcastReceiver`, heartbeat loop, `ClipboardManager` listener, and foreground notification.
- **`ClipboardSyncCoordinator.kt`:** Pure Kotlin, unit-testable state machine handling outbound deduplication, echo suppression, rollback on apply failure, disconnect behavior, and `SyncPowerPolicy` intervals/gating.
- **`NexusProtocol.kt`:** Protocol constants, newline-delimited header parsing, exact-length byte reading, outbound socket helpers, and IP filtering.
- **`MainActivity.kt`:** Binds to `NexusSyncService`, hosts the Compose dashboard, routes window-focus fallback checks to the service, requests `POST_NOTIFICATIONS` on Android 13+, and exposes background sync and battery-settings controls.

---

## How Windows and Android Communicate

### 1. Discovery (mDNS / DNS-SD)
- Both apps use service type `_nexus._tcp.` (Windows queries `_nexus._tcp.local.`).
- **Windows** advertises as `NEXUS-<computername_prefix>` (up to 8 lowercase ASCII alphanumeric characters) on TCP port `47621` (IPv4 listener bound to `0.0.0.0:47621`) with TXT records `app=NEXUS` and `version=0.1.0`, and filters for peers whose instance name starts with `NEXUS-ANDROID`.
- **Android** advertises as `NEXUS-ANDROID` on an OS-assigned ephemeral TCP port (`ServerSocket(0)`) with the same TXT records, ignoring its own service during discovery.
- Windows caches the last working `SocketAddr` per peer ID and ranks candidate IPv4/IPv6 addresses before attempting connection (up to 2 attempts, with a 250 ms pause before retry, 2-second connect timeout, and 3-second read/write timeouts).

### 2. TCP Wire Protocol
Each connection opens with a newline-terminated UTF-8 command header:

| Command | Payload | Success Reply | Purpose |
| --- | --- | --- | --- |
| `NEXUS_PING\n` | None | `NEXUS_PONG\n` | Peer verification and periodic heartbeat |
| `NEXUS_TEST\n` | None | `NEXUS_TEST_ACK\n` | Windows → Android connectivity probe (handled on Android) |
| `NEXUS_CLIPBOARD <byte_len>\n` | `<byte_len>` raw UTF-8 bytes | `NEXUS_OK\n` | Plain-text clipboard transfer |

Error replies returned for invalid clipboard frames include:
- `NEXUS_ERROR invalid_length`
- `NEXUS_ERROR payload_too_large`
- `NEXUS_ERROR truncated_payload`
- `NEXUS_ERROR invalid_utf8` *(Windows receiver)*
- `NEXUS_ERROR queue_unavailable` *(Windows receiver)*
- `NEXUS_ERROR unavailable`, `NEXUS_ERROR handler_unavailable`, `NEXUS_ERROR apply_timeout`, `NEXUS_ERROR apply_failed` *(Android receiver)*

### 3. Liveness & Reconnection
- **Android connectivity monitoring (scheduled):** Heartbeat runs every `5 s` while the app is visible and `20 s` while backgrounded (with `2 s` retry on failure; disconnects after `3` consecutive failures and restarts discovery). An outbound send failure triggers an immediate heartbeat check. While disconnected, discovery refreshes every `20 s` in the foreground and runs bounded `10 s` background bursts with `20 s` / `40 s` / `60 s` backoff while the screen is on.
- **Inbound nudge:** Receiving `NEXUS_PING`, `NEXUS_TEST`, or `NEXUS_CLIPBOARD` while Android considers itself disconnected resets discovery backoff and triggers rediscovery when active networking is allowed.
- **Windows connectivity check:** Calls `test_android_connection` (`NEXUS_TEST`) every `5 s` and tracks connection state against the discovered mDNS peer.

---

## Bidirectional Clipboard Synchronization

### Windows → Android
1. `App.tsx` checks the local Windows clipboard every `1000 ms` (ignoring empty or non-text content).
2. If the text differs from `lastObservedClipboard` and does not match `ignoreNextClipboardText`, Windows invokes `send_clipboard_to_android`.
3. Rust frames `NEXUS_CLIPBOARD <byte_len>\n<utf8_bytes>` and sends it to Android's advertised TCP endpoint, waiting for `NEXUS_OK`.
4. Android validates length (`<= 256 KiB`), reads exact bytes, records `suppressedRemoteText` and `lastSentText` inside `ClipboardSyncCoordinator.prepareInboundApply(...)`, and applies `ClipData.newPlainText("NEXUS", text)` on the main thread (rolling back state if applying fails or times out after `2 s`).
5. When Android's clipboard listener (or focus fallback) subsequently fires for that same text, `suppressedRemoteText` absorbs the event and prevents an echo back to Windows.

### Android → Windows
1. On Android 9 and below, `NexusSyncService`'s `OnPrimaryClipChangedListener` triggers `processClipboardChange("listener")` whenever the clipboard changes—even while NEXUS is backgrounded. Returning focus to `MainActivity` also triggers `processClipboardChange("focus")` as a safety check.
2. `ClipboardSyncCoordinator.evaluateOutbound(...)` skips empty/non-text clips, disconnected states, echo-suppressed remote text, and duplicates of `lastSentText`.
3. If accepted, Android checks the `256 KiB` size limit and sends `NEXUS_CLIPBOARD <byte_len>\n<utf8_bytes>` to Windows port `47621`. On send failure or non-`NEXUS_OK` reply, `lastSentText` is cleared only if it still matches the failed text (so newer clipboard updates are not clobbered).
4. Windows enqueues the validated UTF-8 text in a bounded FIFO queue (capacity `16`, evicting the oldest entry when full) and replies `NEXUS_OK`.
5. `App.tsx` polls `take_remote_clipboard` every `500 ms`, sets `ignoreNextClipboardText` and `lastObservedClipboard`, and writes the text to the Windows clipboard—preventing an echo back to Android.

### Disconnect Behavior
When Android disconnects, `lastSentText` is cleared so local text can be resent after reconnection, while `suppressedRemoteText` is preserved so a delayed listener event for a just-applied remote clipboard does not bounce back to Windows.

---

## Repository Structure

```text
NEXUS/
├── .gitattributes                      # LF for gradlew/*.sh, CRLF for *.bat/*.cmd
├── .gitignore                          # Shared OS, editor, backup, secret, and local config ignores
├── README.md                           # Project overview, architecture, build, test, and roadmap docs
├── windows/                            # Windows desktop app (Tauri 2 + React + TypeScript + Rust)
│   ├── .gitignore
│   ├── package.json
│   ├── package-lock.json
│   ├── index.html
│   ├── tsconfig.json
│   ├── tsconfig.node.json
│   ├── vite.config.ts
│   ├── public/
│   ├── src/
│   │   ├── App.tsx                     # Dashboard UI, connectivity polling, clipboard sync loops
│   │   ├── App.css
│   │   └── main.tsx
│   └── src-tauri/
│       ├── .gitignore
│       ├── Cargo.toml
│       ├── Cargo.lock
│       ├── build.rs
│       ├── tauri.conf.json
│       ├── capabilities/default.json
│       ├── icons/
│       └── src/
│           ├── lib.rs                  # mDNS daemon, TCP server/client, ADB helper, Rust unit tests
│           └── main.rs
└── android/                            # Android companion app (Kotlin + Jetpack Compose)
    ├── .gitignore
    ├── build.gradle.kts
    ├── settings.gradle.kts
    ├── gradle.properties
    ├── gradlew
    ├── gradlew.bat
    ├── gradle/
    │   ├── libs.versions.toml
    │   ├── gradle-daemon-jvm.properties
    │   └── wrapper/
    └── app/
        ├── .gitignore
        ├── build.gradle.kts
        └── src/
            ├── main/
            │   ├── AndroidManifest.xml
            │   ├── java/com/nexus/android/
            │   │   ├── MainActivity.kt             # Compose UI, service binding, focus fallback
            │   │   ├── NexusSyncService.kt         # Foreground service, NSD, TCP server, power policy
            │   │   ├── ClipboardSyncCoordinator.kt # Dedup, echo suppression, SyncPowerPolicy
            │   │   ├── NexusProtocol.kt            # Protocol constants, framing, socket helpers
            │   │   └── ui/theme/
            │   └── res/
            ├── test/java/com/nexus/android/
            │   ├── ClipboardSyncTest.kt            # Sync, power policy, protocol, loopback tests
            │   └── ExampleUnitTest.kt              # Project template test
            └── androidTest/java/com/nexus/android/
                └── ExampleInstrumentedTest.kt      # Project template instrumented test
```

Both subprojects preserve their full independent commit histories via `git subtree add` (without `--squash`):
- Windows subtree root commit: `4582449`
- Android subtree root commit: `4124f62`

---

## Prerequisites & Build Instructions

### Windows Desktop (`windows/`)

**Prerequisites**
- Node.js and npm
- Rust toolchain (Cargo)
- Tauri 2 Windows prerequisites (Microsoft C++ Build Tools and WebView2 Runtime)

**Install dependencies & build frontend**
```powershell
cd windows
npm ci
npm run build
```

> **PowerShell note:** If PowerShell's execution policy blocks `npm.ps1`, use `npm.cmd` instead (for example, `npm.cmd ci` and `npm.cmd run build`).

**Run in development or create a desktop bundle**
```powershell
cd windows
npm run tauri dev
# or
npm run tauri build
```

### Android Companion (`android/`)

**Prerequisites**
- Android Studio or Android SDK command-line tools with a matching JDK (the included Gradle wrapper downloads Gradle `9.6.0`)
- A local, gitignored `android/local.properties` containing `sdk.dir=<path-to-android-sdk>` (automatically generated when opening `android/` in Android Studio)

**Assemble the debug APK**
```powershell
cd android
.\gradlew.bat assembleDebug
```

Output path: `android/app/build/outputs/apk/debug/app-debug.apk`.

---

## Testing Instructions & Verified Coverage

### Windows Rust Unit Tests (`9` tests)
```powershell
cd windows/src-tauri
cargo test
```

Tests in `windows/src-tauri/src/lib.rs`:
- `filters_loopback_and_link_local_and_keeps_ipv6_fallback` — filters loopback/link-local addresses and orders IPv4 ahead of IPv6 fallback.
- `prefers_cached_working_addr_and_non_gateway_ipv4` — prioritizes cached working address and retains non-gateway IPv4 candidates.
- `ignores_stale_cached_addr_not_in_mdns_list` — ignores cached addresses no longer advertised by mDNS.
- `clipboard_framing_utf8_and_newlines_enqueues_and_replies_ok` — verifies framed UTF-8 payloads containing emoji and newlines enqueue and return `NEXUS_OK`.
- `clipboard_queue_evicts_oldest_when_full` — verifies FIFO eviction once the 16-item queue is full.
- `clipboard_rejects_invalid_and_oversized_length` — rejects malformed and oversized lengths without mutating the queue.
- `clipboard_rejects_truncated_payload` — rejects incomplete payloads with `NEXUS_ERROR truncated_payload`.
- `clipboard_rejects_invalid_utf8_payload` — rejects non-UTF-8 bytes with `NEXUS_ERROR invalid_utf8`.
- `ping_replies_pong_without_touching_clipboard_queue` — verifies `NEXUS_PING` → `NEXUS_PONG` isolation from clipboard state.

### Android Host Unit Tests (`10` tests)
```powershell
cd android
.\gradlew.bat testDebugUnitTest
```

Tests in `android/app/src/test/java/com/nexus/android/ClipboardSyncTest.kt` (`9` tests):
- `outboundSendsNewTextAndDeduplicatesRepeats`
- `outboundFailureAllowsRetryWithoutClobberingNewerText`
- `bidirectionalEchoSuppressionBlocksListenerAndFocusDoubleFire`
- `rollbackInboundApplyRestoresPreviousState`
- `disconnectedPreservesSuppressionAndSkipsSend`
- `disconnectedClearsLastSentSoLocalCopyCanResendAfterReconnect`
- `powerPolicyRespectsApiLevelScreenAndConnectionState`
- `protocolParsingAndAddressFilteringMatchExistingContract`
- `loopbackPingAndClipboardTransferPreserveTcpWireFormat`

Plus `1` template test in `ExampleUnitTest.kt` (`addition_isCorrect`).

### Verified Physical Testing
Completed manually on a **Samsung Galaxy Note 8 running Android 9 (API 28)** connected with Windows over a mobile hotspot:
- Bidirectional plain-text clipboard synchronization (Windows ↔ Android) without reopening NEXUS.
- Long-idle background operation with the foreground service notification active.
- Hotspot disconnection and automatic reconnection recovery.

### Not Yet Covered by Automated or Device Tests
- Windows React/TypeScript frontend (`windows/src/App.tsx`) has type-checking and bundling via `tsc && vite build`, but no automated unit or UI tests yet.
- Android `ExampleInstrumentedTest.kt` is still the default template; there are no automated Compose UI or end-to-end device tests yet.
- Physical device testing on **Android 10+ (API 29+)**—including focus-fallback sends, API 33+ notification permission prompting, and API 37 local network permission behavior—has not yet been performed.

---

## Known Limitations

- **Android 10+ (API 29+) background clipboard restrictions:** Android blocks non-IME background apps from reading the global clipboard. Automatic Android → Windows background monitoring works on **Android 9 (API 28) and lower**; on Android 10+, incoming Windows → Android updates still run in the background while Android → Windows sends require focusing NEXUS (using the retained focus fallback).
- **Android 13+ notification permission:** On API 33+, the ongoing foreground service notification requires granting `POST_NOTIFICATIONS` to appear in the notification drawer (auto-granted on Android 9).
- **Android 17 (API 37) local network permission:** `ACCESS_LOCAL_NETWORK` is declared in `AndroidManifest.xml`, but runtime permission prompting is not yet wired into `MainActivity.kt`.
- **OEM battery management:** Aggressive power-saving features (such as Samsung One UI Sleeping Apps / Adaptive Battery) may interrupt long-running background services unless NEXUS is excluded from battery optimization. Force-stopping the app halts the service until reopened.
- **Unencrypted local TCP transport:** Traffic over the LAN is currently plaintext without pairing, authentication, or TLS. Use only on trusted local networks or personal hotspots.
- **Plain text only:** Images, files, rich text, and URIs are not synchronized.
- **Asymmetric payload limits:** Android enforces a `256 KiB` (`262,144` bytes) limit in both directions (`MAX_CLIPBOARD_BYTES`), while Windows allows up to `1,000,000` bytes (`MAX_CLIPBOARD_SIZE`).
- **Windows polling:** Unlike Android's event-driven clipboard monitoring (on OS versions that permit it), the Windows frontend polls the local clipboard every `1000 ms`, the remote receive queue every `500 ms`, peer/system state every `3000 ms`, and connectivity (`NEXUS_TEST`) every `5000 ms`.
- **Deprecated Android NSD APIs:** `NsdManager.resolveService` and `NsdServiceInfo.host` are retained for API 24–28 compatibility and emit compiler deprecation warnings.
- **Placeholder UI sections:** On Windows, **File Transfer**, **Notifications**, and **Settings** show `"This section is coming soon."`, and secondary device cards (`Secondary Laptop`, `Smartwatch`, `Tablet`) are placeholders. On Android, the **File transfer** quick action is currently inactive.

---

## Roadmap

### Completed
- [x] Local network mDNS discovery and framed TCP protocol (`_nexus._tcp.`, `NEXUS_PING`/`NEXUS_PONG`, `NEXUS_TEST`/`NEXUS_TEST_ACK`, `NEXUS_CLIPBOARD`).
- [x] Bidirectional plain-text clipboard synchronization (Windows ↔ Android).
- [x] Deduplication, bidirectional echo suppression, rollback on apply failure, and retry backoff.
- [x] Android foreground service (`connectedDevice`) with ongoing silent notification, **Stop** action, screen-state/network-aware power policy, and window-focus fallback.
- [x] Physical device verification on Samsung Galaxy Note 8 (Android 9 / API 28) covering bidirectional clipboard sync, long-idle background operation, and hotspot reconnection.
- [x] Unified Windows + Android monorepo preserving both commit histories.
- [x] Host-side unit tests for Windows Rust backend (`9` tests) and Android sync/protocol logic (`10` tests).

### In Progress
- [ ] Portfolio readiness (documentation review, repository metadata, and contributor setup).

### Planned
- [ ] Physical device verification on Android 10+ (API 29+), including focus-fallback sending, API 33+ notification permissions, and runtime `ACCESS_LOCAL_NETWORK` permission flow for Android 17 (API 37).
- [ ] Encrypted transport and explicit device pairing / authentication over LAN.
- [ ] Event-driven Windows clipboard monitoring (replacing polling) and unified payload size limits.
- [ ] File transfer between Windows and Android.
- [ ] Notification mirroring.
- [ ] Automated CI workflows and frontend/instrumentation test coverage.
- [ ] Additional desktop/mobile device support and completed Settings views.

---

## Contributing

Contributions are welcome once project guidelines and a license are finalized. Before opening a pull request:

1. Keep changes scoped to the relevant subproject (`windows/` or `android/`) unless updating the shared protocol.
2. Preserve protocol compatibility between Windows and Android—or update both sides and their unit tests together.
3. Run the relevant build and test checks before submitting:
   - Windows: `npm run build` (in `windows/`) and `cargo test` (in `windows/src-tauri/`)
   - Android: `.\gradlew.bat testDebugUnitTest assembleDebug` (in `android/`)
4. Never commit local configuration (`local.properties`), build outputs, signing keys, credentials, or real personal network identifiers.

---

## License

No license file has been added to this repository yet. Until a license is explicitly chosen and published in a root `LICENSE` file, all rights remain reserved by the repository author and permission is not granted for redistribution or reuse.

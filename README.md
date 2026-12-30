# Drift

A polished, modern, secure, ad-free BitTorrent client for **Android** (phones, foldables, tablets) and **Android TV**, powered by a **BitTorrent core written from scratch in Rust** (minimal `unsafe` `libc` syscall wrappers for `openat`/`O_NOFOLLOW`/`fstat` storage hardening) and an adaptive **Jetpack Compose Material 3 Expressive** UI.

> Zero ads · Zero analytics · Zero telemetry · MPL-2.0 Rust Core · GPL-3.0-or-later Android App

---

## Architecture

```
┌────────────────────────────────────────────────────────────────┐
│  Android & Android TV UI Layer (Kotlin / Jetpack Compose)      │
│  • Phone/Tablet/Foldable: Material 3 Expressive (1.4.0)        │
│    Dynamic Color, AMOLED Pure Black, Wavy progress, Sparklines │
│  • Android TV: Compose for TV Material 3 (1.1.0), D-Pad UX     │
│  • Room (RSS/Watched Folders/Tags) + DataStore + Keystore GCM  │
│  • API 34+ UIDT JobScheduler + API 31–33 FGS fallback          │
│  • ConnectivityManager TRANSPORT_VPN kill-switch monitor       │
├────────────────────────────────────────────────────────────────┤
│  UniFFI 0.33.0 Bridge (libdrift_core.so · 16 KB ELF aligned)   │
├────────────────────────────────────────────────────────────────┤
│  Rust Core (rust/drift-core · Tokio async runtime)             │
│  • Strict Bencode + raw info-dict hashing + CWE-22 sanitizer   │
│  • Full MSE/PE RC4-drop1024 Diffie-Hellman (Off/Prefer/Require)│
│  • BEP 3/6/9/10/11/12/15/23/27 + BEP 5/42 Mainline DHT         │
│  • POSIX pread/pwrite storage (zero mmap; exFAT safe)          │
│  • PiecePicker (rarest-first, sequential, streaming cursor)    │
│  • Localhost capability-token HTTP/1.1 Range (206) streamer    │
│  • Hardened LAN WebUI (PBKDF2-SHA256, HttpOnly, 429 lockout)   │
│  • PeerGuardian (.p2p) & eMule (.dat) O(log N) IP blocklist    │
│  • RFC 1928/1929 SOCKS5 + HTTP CONNECT proxy tunneling         │
└────────────────────────────────────────────────────────────────┘
```

---

## Protocol & Security Matrix

| Capability | Details |
|---|---|
| **BitTorrent Core** | BEP 3 wire protocol, BEP 6 Fast extension, BEP 10 extended handshake |
| **Magnets & Discovery** | BEP 9 `ut_metadata` (hex & Base32), BEP 11 `ut_pex`, BEP 5/42 Mainline DHT with global UDP rate limiting & token rotation |
| **Trackers** | HTTP/HTTPS (`rustls` + `ring`, redirects, chunked decoding, HTTPS-only toggle) & BEP 15 UDP |
| **Encryption** | Full MSE/PE Diffie-Hellman + RC4-drop1024 (`Off`, `Prefer`, `Require`) — both initiator & multi-infohash responder |
| **Private Torrents** | BEP 27 enforcement: disables DHT, PEX, and LSD for `.torrent` files and dynamically purges non-tracker peers and disables PEX if BEP 9 magnet metadata sets `private=1` |
| **VPN Kill Switch** | App-level `TRANSPORT_VPN` (`NOT_SUSPENDED`, without `VALIDATED` so non-internet/captive-portal VPN drops still track presence) monitoring cutting peer, DHT bootstrap, MSE `Require`, and LAN cast traffic on drop + shortcut to Android's OS-level *Always-on VPN + Block connections without VPN*. Note: `TRANSPORT_VPN` reports interface presence (including split-tunnel or local DNS-filtering VPNs), so OS-level Always-on VPN is recommended for strict tunnel enforcement. |
| **Proxy & DNS Safety** | SOCKS5 (`ATYP=0x03` remote DNS tunneling) & HTTP CONNECT; skips unproxied UDP trackers & DHT when tracker proxy is active; fails closed by default (`proxyKillSwitch = true`) when a proxy kind is configured without a valid host |
| **Storage Safety** | CWE-22 path-traversal sanitizer, `O_NOFOLLOW`/`openat` traversal, `FdCache` read-write upgrade, non-destructive `move_storage` (hard-link with single-copy `O_EXCL` fallback on FUSE/exFAT), non-destructive SAF export (UUID `.drift-part` temp + `f_frsize` `Os.fstatvfs` + rename), and `.drift.parts` sidecar under `state_dir/parts/` |
| **Local Streaming** | `127.0.0.1` ephemeral port with 128-bit capability URL, `HEAD`/`GET`, `206 Partial Content`, seek-aware picker cursor, connection limits, and write timeouts |
| **Remote WebUI** | Disabled by default; PBKDF2-HMAC-SHA256 (100k iters), `HttpOnly; SameSite=Strict` cookie, pre-auth route/body caps, `Origin`↔`Host` matching, IPv4/IPv6 `/64` + loopback-unified 429 lockout, persisted self-signed TLS cert with IP/hostname SANs, CSP, and zero external CDN dependencies |
| **Android Hardening** | `android:allowBackup="false"`, BiometricPrompt lock with `ACTION_SCREEN_OFF`/keyguard relock and short external-picker grace period, synchronous `FLAG_SECURE` when `secureScreen` or `biometricLock` is enabled, redacted `VISIBILITY_PRIVATE` notifications with authenticated actions, Android Keystore AES-256-GCM secrets (per-field AAD), and expanded risky-file open warnings |

---

## Android Platform Compliance

- **SDK Target:** `minSdk = 31` (Android 12+), `compileSdk = 36`, `targetSdk = 36`.
- **16 KB Memory Page Sizes:** Both `libdrift_core.so` (built with NDK `29.0.14206865` + `-Wl,-z,max-page-size=16384`) and `libjnidispatch.so` (JNA `5.19.1`) ship uncompressed (`useLegacyPackaging = false`) with verified `0x4000` ELF LOAD alignment and 16 KB ZIP offset alignment (`scripts/verify-16kb.sh`).
- **Background Transfers:** Uses **User-Initiated Data Transfer (UIDT)** jobs (`JobScheduler` + `setUserInitiated(true)`, `removeCapability(NET_CAPABILITY_NOT_VPN)`) on Android 14–16 to keep transfers running over VPNs and exempt from App Standby Buckets and the 6-hour `dataSync` foreground service limit, with `DriftForegroundService` fallback (including Android 15+ `onTimeout()` independent main-thread stop timer) for API 31–33 and active LAN WebUI sessions.
- **Dual Distribution Flavors:**
  - `play` (`dev.drift.torrent`): Strictly Google Play compliant — Scoped Storage, MediaStore `Downloads/Drift` export, and SAF `ACTION_OPEN_DOCUMENT_TREE`. **No** `MANAGE_EXTERNAL_STORAGE`. Free-form filesystem paths (`Add`, `Move Storage`, `Create .torrent`) are restricted to the `foss` flavor, and app-internal private directories are blocked on all flavors.
  - `foss` (`dev.drift.torrent.foss`): Adds optional `MANAGE_EXTERNAL_STORAGE` for direct POSIX access to external SD cards and arbitrary folders.

---

## Android TV

Drift includes a dedicated `TvMainActivity` (`LEANBACK_LAUNCHER`) built with **Compose for TV Material 3 (`1.1.0`)**:
- Overscan-safe margins (`48dp` horizontal / `27dp` vertical) with clear D-Pad focus highlights
- Live transfer grid with speed stats & `VPN interface active` / `Direct` / `VPN BLOCKED` badge
- Built-in Media3 ExoPlayer playback (`MediaPlayerActivity`) resolving capability stream URLs in-process after unlock; opening non-media/executable files on TV is blocked
- **Add from Phone (QR)** view starting the encrypted LAN WebUI with an ephemeral in-memory 10-minute pairing PIN (does not overwrite saved WebUI passwords) and a large scannable QR code
- Battery-less TV handling (`pauseOnLowBattery` defaults off on Leanback and ignores invalid battery capacity reports)

---

## Build & Verify

### Prerequisites
- Rust `1.88+` with targets: `aarch64-linux-android`, `x86_64-linux-android`, `armv7-linux-androideabi`
- `cargo-ndk` v4+
- Android SDK Platform 36 & NDK `29.0.14206865`
- JDK 17+

### 1. Run Rust Unit & E2E Swarm Tests
```bash
(cd rust && cargo test --workspace)
```

### 2. Cross-Compile Rust Core & Generate UniFFI Kotlin Bindings
```bash
./scripts/build-rust-android.sh
./scripts/verify-16kb.sh
```

### 3. Build & Test Android APKs
```bash
(cd android && ./gradlew testPlayDebugUnitTest testFossDebugUnitTest assemblePlayDebug assembleFossDebug assemblePlayRelease assembleFossRelease lintPlayDebug)
```

### 4. Verify 16 KB Alignment Inside Built APKs
```bash
./scripts/verify-16kb.sh \
  android/app/build/outputs/apk/play/debug/app-play-debug.apk \
  android/app/build/outputs/apk/foss/debug/app-foss-debug.apk
```

---

## License & Trademark

Drift uses a split open-source license:

- **Rust core, FFI, and scripts (`rust/`, `scripts/`, `.github/`):** [MPL-2.0](rust/LICENSE) — Secondary-License compatible (without Exhibit B), so it works seamlessly inside the GPL-3.0-or-later Android app and can be reused in iOS, macOS, Windows, Linux, and commercial applications.
- **Android & Android TV app (`android/`) and combined Android builds:** [GPL-3.0-or-later](android/LICENSE) (also mirrored at the repository root [LICENSE](LICENSE)).
- **Copyright & component map:** [NOTICE](NOTICE) (`© 2026 Kinjal Bhavsar`).
- **Brand & trademark policy:** [TRADEMARK.md](TRADEMARK.md) — the **Drift** / **Drift Torrent** names, icons, banners, and `dev.drift.torrent*` identifiers are reserved trademarks.
- **Contributions:** [CONTRIBUTING.md](CONTRIBUTING.md).

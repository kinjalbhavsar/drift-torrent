# Google Play Store Submission Guide — Drift (`v0.2.0`)

This guide contains everything you need to publish **Drift** (`dev.drift.torrent`, `versionCode = 2`, `versionName = "0.2.0"`) manually in [Google Play Console](https://play.google.com/console).

---

## 1. Important Pre-Checks (Do These First!)

### A. Public Privacy Policy URL
> **Warning:** `kinjalbhavsar/drift-torrent` is currently a **private** repository. Google Play Console requires a **publicly accessible** (no-login) HTTPS URL for your privacy policy — a link to `PRIVACY.md` inside a private repo will be rejected.

Pick **one** of these options before submitting:
1. Publish [`PRIVACY.md`](../../PRIVACY.md) to a **public GitHub Gist** and link the raw/rendered gist URL.
2. Enable **GitHub Pages** on a public docs repo (or make `kinjalbhavsar/drift-torrent` public when ready).
3. Publish a **Google Doc** to the web (`File → Share → Publish to web`) with the text of `PRIVACY.md`.

### B. Back Up Your Upload Keystore
Google Play App Signing uses your release keystore as the permanent **upload key**:
- **Current path:** `/home/antigravity/.drift-keys/drift-release.jks`
- **Signer DN:** `CN=Kinjal Bhavsar, OU=Drift, O=Drift Torrent, C=US`
- **Certificate SHA-256:** `ee31b9ea926b6309c6621ebc9131bbb48524479180adb0affd56fc8c4387e449`

Back up `drift-release.jks` and `android/keystore.properties` to an encrypted password manager / offline backup **outside** this VM.

### C. Locked Package ID
Once you upload the first `.aab`, Google Play **permanently locks** `applicationId`:
- **Package name:** `dev.drift.torrent`
- **Play flavor guarantees:** Zero `MANAGE_EXTERNAL_STORAGE`, 16 KB ELF/ZIP alignment (`arm64-v8a`, `x86_64`, `armeabi-v7a`), R8 minified & shrunk, language splits disabled (`bundle.language.enableSplit = false`) so the in-app language picker works across all 5 locales.

---

## 2. Store Listing Copy (Policy-Safe, Copy-Paste Ready)

- **App name** *(22 / 30 chars)*:
  ```text
  Drift — Torrent Client
  ```
- **Short description** *(77 / 80 chars)*:
  ```text
  Fast, ad-free BitTorrent client powered by Rust with VPN kill switch & TV UI.
  ```
- **Full description** *(copy-paste directly)*:
  ```text
  Drift is a modern, lightweight, completely ad-free BitTorrent client for Android and Android TV — engineered from the ground up with a custom Rust core and a clean Material 3 interface.

  Download open-source software, Linux distributions, Creative Commons media, public-domain archives, and your own legal P2P files with speed, privacy, and zero clutter.

  KEY FEATURES
  • Custom Rust BitTorrent Engine: Fast, memory-safe P2P transfers with uTP, DHT, peer exchange (PEX), and MSE/PE encryption. Zero OpenSSL bloat.
  • Privacy & Security First: Zero ads, zero analytics, zero telemetry, and zero third-party trackers. Includes an optional VPN kill switch, SOCKS5/HTTP proxy support, biometric/PIN app lock with redacted notifications, and Keystore-encrypted credentials.
  • Sequential Streaming & Built-In Player: Stream supported media files while they download using the integrated Media3 ExoPlayer with Picture-in-Picture (PiP) and subtitle support.
  • Android TV Ready: Purpose-built D-pad interface for living-room TVs alongside the Material 3 phone and tablet UI.
  • Scoped Storage Friendly: Uses Android's Storage Access Framework (SAF) to export completed files and manage watch folders without requiring All Files Access.
  • Power Features: Per-torrent file selection & priority, bandwidth limits & schedules, RSS feed auto-sync, watch folders, encrypted backup/restore, LAN WebUI, and optional remote server profiles.
  • Multilingual: Built-in in-app language switcher supporting English, Deutsch, Español, Français, and हिन्दी.
  • Open Source: Split-licensed under MPL-2.0 (Rust engine) and GPL-3.0-or-later (Android app).

  DISCLAIMER
  Drift is a general-purpose peer-to-peer transfer tool. It contains no built-in search indexers, trackers, or content links. Users are solely responsible for ensuring they have the legal right to download or share any content.
  ```
- **Category:** `Tools`
- **Tags:** `Tools`, `Downloader` / `File management` (up to 5)
- **Contact email:** `kinjal.bhavsr@gmail.com`
- **Website (optional):** `https://github.com/kinjalbhavsar/drift-torrent`

---

## 3. App Content Declarations

### Data Safety Form
- **Does your app collect or share any of the required user data types?** → **No**
- **Does your app use Advertising ID?** → **No**
- *(Optional: declare open-source / encrypted local storage practices; no external servers operated by the developer.)*

### Foreground Service Permissions (`FOREGROUND_SERVICE_DATA_SYNC`)
When Play Console prompts for your `dataSync` justification, paste this:

```text
Drift is a user-initiated BitTorrent P2P file transfer client. On Android 14+ (API 34+), active background downloads use User-Initiated Data Transfer (UIDT) jobs (RUN_USER_INITIATED_JOBS). On Android 12–13 (API 31–33) — and when the user explicitly enables the optional local LAN WebUI server — Drift starts a dataSync foreground service with a persistent, dismissible-by-action notification showing live transfer progress, Pause/Resume/Stop controls, and immediate teardown once transfers stop or complete. Users cannot run hidden background transfers; every session is explicitly initiated by adding or resuming a torrent or enabling the WebUI.
```

- **Demo video (required for FGS declaration, ~20–40s screen recording):**
  1. Open Drift and add a **legal, open-source torrent** (e.g., an Ubuntu Desktop ISO or *Big Buck Bunny*).
  2. Start the download and pull down the notification shade to show the ongoing Drift transfer notification with progress and Pause/Stop controls.
  3. Tap **Pause** or **Stop** to show the transfer stopping and the notification disappearing cleanly.

### Other App Content Items
- **All Files Access (`MANAGE_EXTERNAL_STORAGE`):** Not declared (Play flavor strips this permission completely).
- **Target audience:** Select **13–15, 16–17, and 18+** (or **18+** only). **Do NOT select under 13** to avoid Families Policy requirements.
- **Content rating (IARC questionnaire):**
  - Category: `Utility, Productivity, Communication, or Other`
  - Violence / Sexual / Profanity / Gambling / Controlled substances: **No**
  - Users interact / share user-generated content publicly: **No** (no built-in social feed or content catalog)
  - Ads / In-app purchases / Digital goods: **No**
- **News app / Government app / Financial features / Health features / COVID-19:** **No**
- **App access:** All features available without login credentials.

---

## 4. Graphics & Screenshots Checklist

### Ready to Upload (Included in `assets/` and Drive folder)
| Asset | File | Spec |
|---|---|---|
| App icon | `play-icon-512x512.png` | `512 × 512` PNG |
| Feature graphic | `play-feature-graphic-1024x500.png` | `1024 × 500` RGB PNG (no alpha) |
| Android TV banner *(optional TV track)* | `play-tv-banner-1280x720.png` | `1280 × 720` RGB PNG (no alpha) |

### Screenshots to Capture on Your Device (Before Submission)
Play Console rejects empty or policy-risky screenshots — **always show legal/open-source torrents** (e.g., *Ubuntu ISO*, *Debian ISO*, *Big Buck Bunny*, *Sintel*):
- **Phone screenshots (min 2, recommended 4–6, 16:9 or 9:16, JPEG/PNG):**
  1. Home / Downloads queue (active legal torrent with speed sparkline & progress)
  2. Torrent Detail / Files & Piece Map
  3. Settings showing **VPN Kill Switch**, Proxy, and Biometric Lock
  4. Dark theme / Add Torrent sheet
- **Tablet screenshots (optional):** 7" and/or 10" screenshots if targeting large screens.
- **Android TV screenshots (min 1 if enabling TV form factor, `1280×720` or `1920×1080` PNG/JPEG):**
  - Capture `TvMainActivity` showing D-pad focus highlight on a legal torrent.

---

## 5. Uploading & Rolling Out in Play Console

1. **Create App:** Name `Drift — Torrent Client`, default language `English (United States)`, App, Free.
2. **Play App Signing:** Choose Google-managed app signing key (default) — your `.aab` signature is registered as the **Upload key**.
3. **Upload to Internal Testing First:**
   - Go to **Testing → Internal testing → Create new release**.
   - Upload **`drift-v0.2.0-play-release.aab`** (verify checksum against `SHA256SUMS-aab.txt`).
   - Add release notes: `Initial Play Store release (v0.2.0): Rust BitTorrent engine, Material 3 + Android TV UI, VPN kill switch, SAF export, 16 KB page-size ready.`
   - Save, publish to Internal testing, add your Google account, and install via Play Store link to verify end-to-end (including in-app language switching & SAF export).
4. **Closed Testing (Personal Developer Accounts Created After Nov 2023):**
   - Promote the same release to **Closed testing**.
   - Recruit **at least 12 testers** opted in continuously for **14 days** before applying for **Production** access.
5. **Production Rollout & Android TV Track:**
   - Once approved, promote the verified build to **Production**.
   - Optional: Enable Android TV under **Release → Setup → Advanced settings → Form factors → Android TV**, upload `play-tv-banner-1280x720.png` and TV screenshots, and opt in the release.
6. **Future Updates:**
   - Increment `versionCode` (e.g., `2 → 3`) and `versionName` in `android/app/build.gradle.kts` before building each new `.aab`.

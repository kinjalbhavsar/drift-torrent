# Privacy Policy — Drift

**Effective Date:** December 31, 2026  
**Developer:** Kinjal Bhavsar  
**Application:** Drift (`dev.drift.torrent`)

Drift is an open-source, ad-free, privacy-first BitTorrent client for Android and Android TV. Your privacy is fundamental to Drift's design: **Drift collects no personal data, sends no analytics or telemetry, contains no advertising or tracking SDKs, and shares no data with third parties.**

## 1. Data Collection & Sharing

- **Personal Information:** Drift does not require an account and does not collect your name, email address, phone number, contacts, location, or device advertising ID.
- **Analytics & Crash Reporting:** Drift includes **no** analytics, telemetry, usage tracking, or third-party crash-reporting SDKs.
- **Advertising:** Drift displays **no** ads and includes **no** ad networks or monetization trackers.
- **Third-Party Sharing:** Because Drift does not collect user data, no user data is sold, rented, or shared with third parties.

## 2. On-Device Data

All app data stays strictly on your device unless you explicitly choose to export or back it up:

- Torrent metadata, transfer history, RSS feeds, watch folder rules, tags, and app preferences are stored locally in Drift's private app storage (Room database and DataStore).
- Optional credentials you enter (such as WebUI password hash, SOCKS5/HTTP proxy credentials, indexer API keys, or remote server passwords) are encrypted on-device using the Android Keystore.
- Optional backups created via **Export Encrypted Backup** are encrypted locally with a passphrase you choose and saved only to the destination you select via Android's Storage Access Framework (SAF).
- Android cloud auto-backup is disabled (`android:allowBackup="false"`).

## 3. Storage & Permissions

On Google Play (`dev.drift.torrent`), Drift uses **scoped storage** and Android's **Storage Access Framework (SAF)**:

- Drift does **not** request `MANAGE_EXTERNAL_STORAGE` ("All files access") on Google Play.
- When you choose an export folder, watch folder, `.torrent` file, or backup destination, Drift accesses only the specific files or directories you explicitly grant via the system file picker.
- Optional biometric/PIN app lock uses Android's system `BiometricPrompt`; biometric data is never accessed by or exposed to Drift.
- Optional `POST_NOTIFICATIONS` permission is used solely for local download progress, completion, VPN kill-switch, and error alerts (with sensitive torrent names redacted when app lock is enabled).

## 4. Network Activity & User-Initiated Connections

Drift is a peer-to-peer (P2P) BitTorrent client. When you use Drift, network connections are made **directly from your device** only as initiated or configured by you:

- **BitTorrent Peers, Trackers & DHT:** Like any BitTorrent client, joining a torrent swarm reveals your device's IP address (or your VPN/proxy IP address, if enabled) to other peers, trackers, and DHT nodes participating in that swarm.
- **VPN Kill Switch & Proxy:** Drift provides an optional VPN kill switch and SOCKS5/HTTP proxy support to help protect your network privacy.
- **Optional Features:** RSS feed sync, user-configured search indexers, remote server profiles (e.g., qBittorrent/Transmission), and the optional local LAN WebUI communicate directly with the URLs/addresses you configure. Drift includes no built-in content indexers and sends no traffic to developer-operated servers.

## 5. Children's Privacy

Drift is not directed toward children under 13 and does not knowingly collect personal information from anyone, including children.

## 6. Changes to This Policy

If Drift's privacy practices change in a future release, this policy will be updated with a new effective date before the updated version is distributed.

## 7. Contact

If you have questions about this privacy policy or Drift's source code:

- **Developer:** Kinjal Bhavsar
- **Repository / Issues:** https://github.com/kinjalbhavsar/drift-torrent/issues
- **Email:** kinjal.bhavsr@gmail.com

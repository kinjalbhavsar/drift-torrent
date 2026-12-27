# Contributing to Drift

Thank you for your interest in contributing to Drift!

## Component Licenses

Drift uses a split open-source license (see [NOTICE](NOTICE) for full details):

- **`rust/`, `scripts/`, and `.github/`** — licensed under the
  **Mozilla Public License 2.0 (`MPL-2.0`)** ([`rust/LICENSE`](rust/LICENSE)).
  The Exhibit B ("Incompatible With Secondary Licenses") notice does **not**
  apply, keeping the Rust engine compatible with both the GPL-3.0-or-later
  Android app and future iOS/macOS/desktop or commercial distributions.
- **`android/`** — licensed under the
  **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)**
  ([`android/LICENSE`](android/LICENSE) and root [`LICENSE`](LICENSE)).

By submitting a pull request, you agree that your contribution is licensed under
the license applicable to the files you modify (`MPL-2.0` without Exhibit B for
`rust/`, `scripts/`, and `.github/`; `GPL-3.0-or-later` for `android/`).

## Contributor License Agreement (CLA)

To keep official cross-platform distributions (including Apple App Store,
Google Play, and any future commercial or dual-licensed editions) legally
unencumbered, the maintainer may require contributors to sign a Contributor
License Agreement (CLA) before merging non-trivial third-party pull requests.

## Trademarks & Brand Assets

Code contributions and open-source licenses do **not** grant rights to the
**Drift** / **Drift Torrent** names, app icons, banners, or
`dev.drift.torrent*` identifiers. See [TRADEMARK.md](TRADEMARK.md) before
publishing any fork or modified build.

## Submitting Changes

- Run `cargo test --workspace` and `cargo clippy --workspace --all-targets -- -D warnings`
  for Rust changes.
- Run `./android/gradlew -p android testPlayDebugUnitTest testFossDebugUnitTest lintPlayDebug lintFossDebug --no-daemon`
  for Android changes.
- Keep `play` flavor strictly free of `MANAGE_EXTERNAL_STORAGE` and keep all
  native libraries 16 KB ELF page-aligned (`./scripts/verify-16kb.sh`).

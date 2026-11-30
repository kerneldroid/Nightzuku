# AGENTS.md

Engineering guidelines for contributors and coding agents working on Nightzuku.

## 1. Repository & Branching

- **Working branch:** Always work on `dev`. Never commit or push directly to `main`.
- **Commit hygiene:** Keep commits small, logical, and well-scoped. Squash noisy fixup commits before pushing. Use GitHub noreply author addresses when requested.
- **Releases:** Official releases are built, signed, and attested exclusively by `.github/workflows/release.yml` with GitHub immutable releases enabled. Do not add local release-signing steps or maintainer-only setup instructions to user-facing docs.

## 2. Codebase Architecture

- `:manager` — Android app (`kerneldroid.nightzuku`), Kotlin + Jetpack Compose (Material 3 Expressive). `minSdk = 25`, `compileSdk = targetSdk = 37` (Android 17).
  - Form-factor routing uses `EnvironmentUtils.isTV(context)` (`androidx.tv.material3` / `TvShizukuTheme`) and `EnvironmentUtils.isWatch(context)` (`androidx.wear.compose.material3` / `WearShizukuTheme`).
  - **Automation & Intents** (`moe.shizuku.manager.control`): `NightControlProvider` (`kerneldroid.nightzuku.control`), `NightControlReceiver` (`kerneldroid.nightzuku.action.CONTROL`, disabled in manifest by default), `ControlAccessRequestActivity`, `ControlPolicyStore`, `ControlSecurityEngine`, `ControlCrypto`.
  - **Startup & ADB** (`moe.shizuku.manager.adb`, `receiver`, `service`): `DirectBootStartService` (`LOCKED_BOOT_COMPLETED`), `AdbBootStartScheduler` (`JobScheduler`), `AdbMdns`, `AdbPortScanner`, `AdbSettings`.
- `:server` — Privileged `shizuku_server` process (`ShizukuService`, `UserAccessPolicy`, `UsersCompat`, Binder dispatch).
- `:common` — Shared compatibility and diagnostics (`InstalledPackagesCompat`, `SmartLogEngine`).
- `:nightdog` — Server-side heartbeat and system-service binder recovery watchdog.
- `:api`, `:provider`, `:starter`, `:shell`, `:rish` — Client API, Binder provider, shell/rish helpers.
- `rust/` — Native `starter` (`libshizuku.so`) and `adb_pairing` crates built via `cargo-ndk`.

### Removed features (do not reintroduce)
- Embedded **ADB Modules** runtime / WebUI / catalog.
- **LPE Connectors** (`ShizukuConnectorProvider`).

## 3. Core Engineering Standards

### Attribution & Credits
- Whenever you adapt code, algorithms, or non-trivial architectural ideas from upstream or third-party projects, **always add explicit credits** (author/project name and link) in code comments and/or the **Credits** section of `README.md`.
- Verify license compatibility with Apache License 2.0 before incorporating external code. Never copy code blindly.

### Localization & Strings
- Whenever adding, changing, or removing user-facing features, update `manager/src/main/res/values/strings.xml` and keep all localized `manager/src/main/res/values-*/strings.xml` files consistent.
- Remove unused strings when deleting features.
- Keep settings labels and summaries concise and scannable (avoid multi-sentence walls of text).
- User-facing diagnostic logs are named **Debug Logs** (not "Smart Logs").

### Android Platform Accuracy & Nuances
- Always verify current Android platform behavior before assuming legacy APIs work on Android 15–17+ (API 35–37). Check `docs/android17/README.md` and actual source files first.
- Account for real Android nuances:
  - **Android 17+ (API 37):** `ACCESS_LOCAL_NETWORK` permission for mDNS/LAN discovery; `SettingsProvider` redaction of `adb_enabled` and `adb_wifi_enabled` (`0` returned to ordinary apps on QPR1/QPR3); hidden API signature changes (`IPackageManager.getInstalledPackages`, `IUserManager.getUsers`, `IAdbManager.denyWirelessDebugging`, `IPermissionManager` deviceId).
  - **Direct Boot:** Device-protected storage (`createDeviceProtectedStorageContext()`) is required for boot/control state accessed before first unlock (`ACTION_LOCKED_BOOT_COMPLETED`).
  - **Android 14+ (API 34+):** Broadcast sender identity (`sentFromPackage`) requires the sender to opt in via `BroadcastOptions.setShareIdentityEnabled(true)`.
  - **Multi-user & isolation:** Respect `UserAccessPolicy` (primary user, Work Profile, secondary users, and Knox / Private Space / Secure Folder / clone isolation).

### Security Discipline
- Prefer Binder/ContentProvider IPC with kernel-enforced `Binder.getCallingUid()` + verified `callingPackage` + APK signing certificate SHA-256 pinning over unauthenticated broadcasts.
- Never store raw authentication secrets in plaintext `SharedPreferences`; encrypt with Android Keystore AES-256-GCM and verify with constant-time `MessageDigest.isEqual`.
- Protect external control endpoints with scopes, replay protection (nonces + freshness windows), and brute-force rate limiting. Keep external control surfaces disabled by default.

### UI & Layout Discipline
- Reuse existing Material 3 Expressive primitives in `ShizukuExpressive.kt` (`SettingsMasterSwitchCard`, `SettingsSection`, `SettingsItem`, `SettingsSwitchItem`, `ShizukuLazyScaffold`).
- Avoid duplicate action buttons, redundant section headers that repeat the TopAppBar or item title, and unnecessary empty-state clutter.
- Keep Phone, Android TV, and Wear OS code paths compiling and consistent.

## 4. Verification & Testing

- **Build:** `./gradlew :manager:assembleDebug` (also run automatically on push to `dev` via `.github/workflows/app.yml`).
- **JVM & Robolectric unit tests:** `./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :nightdog:testDebugUnitTest :server:testDebugUnitTest :manager:testDebugUnitTest` (or trigger `.github/workflows/unit-tests.yml` on `dev`).
- **Rust native tests:** `cargo test --manifest-path rust/Cargo.toml -p starter -p adb_pairing --locked` (required whenever `rust/` changes).
- **Emulator / device testing:** Recommended for substantial behavioral, boot/Direct Boot, wireless ADB, server IPC, or UI/layout changes, though not mandatory for small isolated changes, documentation updates, or pure unit-tested logic.
- **Honesty:** Report only checks actually executed. Never fabricate test runs, device verification, or Android API behavior.

# Deferred / Future Features

This directory holds prototypes, companion tools, and forward-looking research notes that are **not active, not built, and not shipped** in current Nightzuku releases (starting with `r67`).

Active application modules (`:manager`, `:server`, `:common`, `:nightdog`, `:starter`, `:shell`, `rust/`) and GitHub Actions workflows do **not** depend on anything inside `.future/`.

## Contents

- [`device-owner/`](device-owner/README.md) — Archived `DeviceOwnerBridge` offline `DevicePolicyManager` privilege APIs and opt-in receiver design (`DeviceOwnerBridge.kt`, `DeviceOwnerBridgeTest.kt`).
- [`nightzuku-lan-starter/`](nightzuku-lan-starter/README.md) — Standalone Rust LAN/OpenWrt/PC mDNS auto-starter prototype for Android 17+ ADB Wi-Fi 2.0 / potential future `adbd` loopback restrictions.
- [`adb-loopback-restriction-memo.md`](adb-loopback-restriction-memo.md) — Triage notes tracking upstream AOSP discussions around restricting `adbd` on localhost (`127.0.0.1`).

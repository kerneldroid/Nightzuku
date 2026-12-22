<h1><img src="docs/assets/nightzuku-icon.svg" width="48" height="48" align="absmiddle" alt=""> Nightzuku</h1>

Nightzuku is an Android service that lets authorized apps call system APIs through Binder. It is based on Shizuku and runs with ADB permissions or, on rooted devices, root permissions. The manager has dedicated interfaces for phones and tablets, Android TV, and Wear OS.

[Download](https://github.com/kerneldroid/Nightzuku/releases) · [User Wiki](https://github.com/kerneldroid/Nightzuku/wiki) · [Verify a release](docs/releases.md) · [Report a vulnerability](SECURITY.md)

## Get started

1. Download the standard release APK. Its package ID is `kerneldroid.nightzuku`.
2. Start the service with wireless debugging on Android 11 or later, ADB from a computer, or root on an already rooted device.
3. Open a compatible app and review its access request. Use **Authorized Apps** in Nightzuku to manage existing grants.

Nightzuku requires Android 7.1 or later. Startup options vary by device and Android version. See the [setup guide](https://github.com/kerneldroid/Nightzuku/wiki/Getting-Started) for compatibility, pairing, and start-on-boot instructions.

Googlebook OS support is verified on `dev` (tested on gbOS86 with Wireless debugging and KernelSU). [Googlebook guide](docs/googlebook.md)

## Features

- **App access controls** include session-only grants, a global access pause, and configurable user and profile access.
- **Client compatibility** covers the native Nightzuku Binder API and the legacy Shizuku interface. You can disable the legacy interface in **Security & Access**.
- **Automation & Intents** provides a kernel-verified `ContentProvider` (`kerneldroid.nightzuku.control`) and replay-protected HMAC-SHA256 broadcast intents with scoped per-app keys. See [Automation and Intents](docs/automation-and-intents.md).
- **[Offline restart](docs/offline-restart.md)** lets the owner restart an ADB server without Wi-Fi or keep a temporary standby session. Enable it in Settings.
- **Service diagnostics** include Debug Logs and [NightDog](docs/nightdog.md), an optional in-server watchdog that recovers stalled threads and system-service binders inside `shizuku_server`.

ADB Modules and LPE Connectors have been removed from the current development branch.

## Screenshots

<details>
<summary>Phone, Wear OS, and Android TV</summary>

| Phone | Wear OS | Android TV |
| :---: | :---: | :---: |
| <img src="screenshots/phone/main.png" width="175" alt="Nightzuku home on a phone"> | <img src="screenshots/wearos/main.png" width="135" alt="Nightzuku home on Wear OS"> | <img src="screenshots/tv/main.png" width="310" alt="Nightzuku home on Android TV"> |

[Browse all screenshots](screenshots). Captures may lag behind the current build.

</details>

## Build from source

Use JDK 21, Android SDK 37 and Build Tools 37.0.0, Android NDK 29.0.14206865, and stable Rust with `cargo-ndk`. The [App workflow](.github/workflows/app.yml) lists the SDK packages and Rust targets used in CI.

```sh
git clone --recurse-submodules https://github.com/kerneldroid/Nightzuku.git
cd Nightzuku
./gradlew :manager:assembleDebug
```

- [API and integration guide](https://github.com/kerneldroid/nightzuku-api)
- [Automation and Intents](docs/automation-and-intents.md)
- [Android 17 compatibility research](docs/android17/README.md)
- [Googlebook and headless Android users](docs/googlebook.md)
- [Unit test workflow](.github/workflows/unit-tests.yml)

## License

Licensed under the [Apache License 2.0](LICENSE). Launcher artwork may only be used to represent Nightzuku. Derived builds must use their own branding and must avoid the Shizuku name and compatibility stub ID `moe.shizuku.privileged.api`.

## Credits

- **[MonetSU](https://github.com/monetcarlos2026/MonetSU)** — Offline Restart idea by MonetCarlos.
- **RikkaApps/Shizuku** — upstream architecture and Binder protocol. [Upstream project](https://github.com/RikkaApps/Shizuku)
- **Razgame** — app list fix. [Fork](https://github.com/Razgame/Shizuku) · [Nightzuku commit](https://github.com/kerneldroid/Nightzuku/commit/6ea7e74984f860398760f5111a15083ea004c842)
- **Porter (d4rken-org)** — ideas for signature verification, config ownership, safer permission prompts, and wireless ADB discovery. [Porter](https://github.com/d4rken-org/porter)
- **Dimzuku and BombPerry’s Shizuku fork** — ideas for wireless ADB startup before unlock, loopback scanning, and port history. [Dimzuku](https://github.com/Dimlos-jp/Dimzuku) · [BombPerry’s fork](https://github.com/BombPerry/Shizuku)
- **thedjchi** — feature ideas adopted in Nightzuku. [GitHub](https://github.com/thedjchi)

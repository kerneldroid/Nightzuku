# Memo: Potential On-Device ADB Loopback (`127.0.0.1`) Restriction

> **Status:** Upstream discussion only — not a finalized AOSP policy or shipping commit as of November 2026. Kept as a triage reference for future Android 17/18 QPR builds.

## Background

- **CVE-2026-0073** (disclosed May 2026, patched in SPL `2026-05-01`/`2026-05-05`): `adbd_tls_verify_cert()` in `packages/modules/adb/daemon/auth.cpp` treated any non-zero `EVP_PKEY_cmp()` return (including negative errors) as a valid key match. Because `adbd` binds to `INADDR_ANY`, unpatched Android 14–16 QPR2 devices with Wireless Debugging enabled were vulnerable to zero-click TLS bypass on local networks.
- **[Google IssueTracker #526109803](https://issuetracker.google.com/issues/526109803)** (June 2026): requested interface-specific binding for `adbd`. An Android ADB maintainer proposed restricting `adbd` exclusively to `wlan0` to block localhost (`127.0.0.1`) connections from on-device apps.

## Impact on Nightzuku if shipped

Rootless on-device startup (`BootCompleteReceiver`, `DirectBootStartService`, `AdbBootStartJobService`, and manual Wireless ADB) connects `AdbClient` back to `adbd` on the same device.

If `adbd` (`TlsServer` in `packages/modules/adb/daemon/adb_wifi.cpp`) rejects loopback or same-device sockets:
1. On-device rootless wireless ADB startup fails (`ECONNREFUSED`, `EPERM`, or `ETIMEDOUT`) even when `AdbMdns` resolves the port.
2. Hardcoding `wlan0` also breaks VPN and Ethernet ADB workflows unless an interface selector is provided.

Two realistic upstream outcomes:
- **Opt-in Developer toggle:** Loopback ADB is off by default but re-enableable in Developer options (requires only a UX prompt).
- **Hard removal on `user` builds:** No on-device non-root API can replace loopback ADB.

## AOSP triage checkpoints

When inspecting new Android 17/18 QPR or Canary images, check:
- `packages/modules/adb/daemon/adb_wifi.cpp` (`TlsServer`, `SO_BINDTODEVICE`, `wlan0` binding, peer-IP filters)
- `packages/modules/adb/daemon/main.cpp` (`setup_mdns`, `service.adb.listen_addrs`)
- `frameworks/base/services/core/java/com/android/server/adb/AdbDebuggingManager.java` (policy flags / Developer options toggles)
- `system/sepolicy/private/untrusted_app*.te` and `netd` / eBPF filters targeting local `adbd` ports

## Non-root paths unaffected by a loopback ban

1. **External LAN / OpenWrt / PC mDNS starter (`tools/nightzuku-lan-starter`):** Connects over `wlan0` (not `127.0.0.1`) when ADB Wi-Fi 2.0 advertises `_adb-tls-connect._tcp` and launches `libshizuku.so`.
2. **Device Owner bridge (`DeviceOwnerBridge` / `NightzukuDeviceAdminReceiver`):** Opt-in under **Settings → Security** (disabled at runtime by default to prevent accidental provisioning), provisioned once via `adb shell dpm set-device-owner`, and revocable or transferable (API 28+) from **Settings → Security**. Operates offline across reboots for supported device-owner operations.
3. **USB-C ADB host (ESP32-S3 / secondary Android device):** Uses `usb-ffs` with a pre-authorized key in `/data/misc/adb/adb_keys` to launch `libshizuku.so` without Wi-Fi or loopback.
4. **Root (`su`) / tethered PC (`adb shell`):** Unchanged baseline methods.

## References

- [Google IssueTracker #526109803](https://issuetracker.google.com/issues/526109803)
- [RunZero — CVE-2026-0073 analysis](https://www.runzero.com/blog/android-debug-bridge/)
- [Android Developers Blog — Wireless Debugging ADB Wi-Fi 2.0](https://android-developers.googleblog.com/2026/09/wireless-debugging-adb-wifi-2.html)
- [Developers Digest — On-device ADB analysis](https://www.developersdigest.tech/blog/android-restrict-on-device-adb-hn-analysis)
- [Android Authority — Potential on-device ADB changes](https://www.androidauthority.com/google-android-on-device-adb-changes-discussion-3691371/)

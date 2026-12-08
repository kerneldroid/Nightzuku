# Device Owner Bridge (Deferred)

Archived offline `DevicePolicyManager` bridge (`DeviceOwnerBridge.kt`) and its Robolectric test suite (`DeviceOwnerBridgeTest.kt`).

## What was moved here

- Future policy helper APIs that were never wired into active UI/IPC:
  - `ensureUsbDebuggingEnabled`
  - `setApplicationHidden`
  - `setPackagesSuspended`
  - `setPermissionGrantState`
  - `setDelegatedScopes`
  - `clearApplicationUserData`
- The explicit opt-in toggle design (`DEVICE_ADMIN_RECEIVER_ENABLED` in `ShizukuSettings`) allowing users to re-enable `NightzukuDeviceAdminReceiver` before manual `dpm set-device-owner` setup.

## Why a minimal recovery shim stays in `:manager`

Nightzuku `r66` shipped with `NightzukuDeviceAdminReceiver` enabled in `AndroidManifest.xml`.
Under AOSP `DevicePolicyManagerService.handlePackagesChanged()`, removing or manifest-disabling an active Device Owner receiver during an in-place upgrade (`adb install -r`) drops `ActiveAdmin` from `mAdminMap` while leaving the package recorded in `device_owner_2.xml`, causing `clearDeviceOwnerLocked()` to fail with a `NullPointerException` in `system_server`.

To keep upgrades safe for users already provisioned on `r66`, `:manager` retains only a minimal hidden recovery shim (`moe.shizuku.manager.admin.DeviceAdminRecovery` + `NightzukuDeviceAdminReceiver` with `android:visible="false"`):

- On all normal devices (not currently DO/PO/Admin), the receiver is unconditionally disabled at runtime once unlocked, and no Device Admin UI or opt-in toggle is shown anywhere.
- Only if a device is already actively provisioned (e.g. from `r66`), Nightzuku exposes in-app Revoke and Ownership Transfer (API 28+) so the user can cleanly release control without factory-resetting.

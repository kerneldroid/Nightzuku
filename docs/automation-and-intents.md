# Automation and Intents

Nightzuku exposes an authenticated control plane for starting, stopping, restarting, querying, and configuring the service from automation tools and third-party apps. It is disabled by default and configured in **Settings → Automation & Intents**.

## Transports

Nightzuku provides two control transports:

1. **Control ContentProvider (recommended for apps)** — `content://kerneldroid.nightzuku.control`
   - Caller UID and package are verified by the Android kernel (`Binder.getCallingUid()` cross-checked against `PackageManager.getPackagesForUid()`).
   - App grants are pinned to the APK signing certificate SHA-256 digest.
   - Returns synchronous, structured `Bundle` responses.
   - Supports optional single-use challenge-response HMAC-SHA256 verification.
2. **Control BroadcastReceiver (for Tasker, MacroDroid, Automate, ADB)** — `kerneldroid.nightzuku.action.CONTROL`
   - Component `moe.shizuku.manager.control.NightControlReceiver` is disabled in the manifest by default and dynamically enabled/disabled from Settings.
   - Enforces replay-protected HMAC-SHA256 signatures by default (`±60 s` timestamp window, bounded nonce cache, constant-time comparison).
   - Supports optional per-profile scoped keys when **Require HMAC-SHA256** is disabled globally and on the individual key.
   - On Android 14+, package-bound keys enforce sender identity (`sentFromPackage` + signing certificate match) when **Strict sender check** is enabled.
   - Supports ordered broadcasts (`sendOrderedBroadcast`), returning `resultCode` and structured `resultExtras`.

## Security model

Package-bound grants require the installed app's signing certificate. If an existing grant has no certificate pin, create it again with the app installed.

| Control | Behavior |
| :--- | :--- |
| Key storage | Per-client 256-bit secrets are encrypted at rest with Android Keystore AES-256-GCM and paired with SHA-256 verifiers. Raw secrets are shown once at creation/rotation. |
| Scopes | Every grant/key is restricted to explicit scopes: `start`, `stop`, `restart`, `status`, `nightdog`. |
| Constant-time checks | All HMAC digests, key verifiers, and signing-cert digests use `MessageDigest.isEqual`. |
| Replay protection | Provider challenges expire after `30 s` and are single-use. Intent nonces (8–128 characters, excluding `|` and control characters) are tracked for the full lifetime of the signed request. New signed requests are temporarily rate-limited when the replay cache is full. |
| Brute-force lockout | `5` consecutive authentication failures within `5 min` lock the caller/key bucket with exponential backoff (`60 s` up to `15 min`). |
| Reload | Tapping **Reload** in Settings re-reads policy and keys, re-syncs the receiver, and clears pending provider challenges and lockouts. Consumed intent nonces keep their expiration times. |

## Commands and scopes

| Command (`command`) | Required scope(s) | Optional extras | Description |
| :--- | :--- | :--- | :--- |
| `start` | `start` | `mode` (`auto` \| `root` \| `adb`) | Starts the server if stopped. |
| `stop` | `stop` | `pause_nightdog` (`Boolean`, default `true`) | Stops the server and cancels pending recovery. Changing the NightDog setting also requires the `nightdog` scope. |
| `restart` | `restart` | `mode`, `pause_nightdog` | Stops (if running) and starts the server. |
| `toggle` | `start`, `stop` | `mode`, `pause_nightdog` | Stops if running; starts if stopped. |
| `status` | `status` | — | Returns running state, UID, version, and NightDog state. |
| `nightdog_enable` | `nightdog` | — | Enables NightDog watchdog. |
| `nightdog_disable` | `nightdog` | — | Disables NightDog watchdog. |

### NightDog and signed commands

An intentional stop cancels pending recovery even if the server is already down. For `stop`, `restart` and `toggle`, only privileged Provider callers and clients with the `nightdog` scope can also disable the saved NightDog setting. Other callers keep their existing start and stop permissions.

Both transports use the original four-field HMAC payload when `pause_nightdog` is omitted or true. To send `pause_nightdog=false` with a signed `stop`, `restart` or `toggle`, append the literal `|pause_nightdog=false` before computing the HMAC. For example, sign `stop|<timestamp>|<nonce>|auto|pause_nightdog=false`. Existing signed automations that explicitly send false must update their signature. The default mode is `auto`.

## App integration

### 1. Request authorization

Launch `kerneldroid.nightzuku.intent.action.REQUEST_CONTROL_ACCESS` with `startActivityForResult` / Activity Result API. Nightzuku resolves the caller from `callingActivity` / `launchedFromPackage` (never from extras) and displays an approval dialog showing the package name, signing-certificate fingerprint, and scopes.

Request extras:
- `scopes` (`ArrayList<String>`): requested scopes (defaults to `start`, `stop`, `status`).
- `request_key` (`Boolean`, default `false`): also issue a one-time 256-bit per-app HMAC key.
- `reason` (`String`, optional): short explanation shown in the consent dialog.

Result extras (`RESULT_OK`):
- `granted` (`Boolean`)
- `key_id` (`String`)
- `scopes` (`ArrayList<String>`)
- `provider_authority` (`String`: `kerneldroid.nightzuku.control`)
- `action_control` (`String`: `kerneldroid.nightzuku.action.CONTROL`)
- `client_key` (`String`, present only when `request_key` was approved)

### 2. Call the ContentProvider

```kotlin
val uri = Uri.parse("content://kerneldroid.nightzuku.control")

// Check authorization state
val desc = contentResolver.call(uri, "describe", null, null)

// Execute a command (UID + signing cert verified by kernel)
val args = Bundle().apply {
    putString("command", "start")
    putString("mode", "auto")
}
val reply = contentResolver.call(uri, "execute", null, args)
val ok = reply?.getBoolean("ok") == true
val code = reply?.getString("code")
```

For challenge-response HMAC via Provider:
1. Call method `"challenge"` → returns `nonce` and `expires_at`.
2. Compute `signature = hex(HMAC-SHA256(client_key, "<command>|<timestamp>|<nonce>|<mode>"))`.
3. Call method `"execute"` with `command`, `mode`, `key_id`, `timestamp`, `nonce`, and `signature`.

### 3. Send a Broadcast Intent

Action: `kerneldroid.nightzuku.action.CONTROL`  
Component: `kerneldroid.nightzuku/moe.shizuku.manager.control.NightControlReceiver`

**HMAC-SHA256 mode (default):**
- Extras: `command`, `mode` (optional, default `auto`), `key_id`, `timestamp` (epoch seconds), `nonce` (unique, 8–128 characters), `signature`.
- Canonical payload: `"${command.lowercase()}|$timestamp|$nonce|${mode.lowercase()}"`.

**Scoped key mode (for simple automation tools):**
- Disable **Require HMAC-SHA256** in Settings and create a key with **HMAC-SHA256 only** unchecked.
- Extras: `command`, `key_id`, `key` (and optional `mode`, `pause_nightdog`).

## Response fields and codes

Both Provider replies and ordered broadcast `resultExtras` return:
- `ok` (`Boolean`), `code` (`String`), `message` (`String`), `command` (`String`)
- `running` (`Boolean`), `uid` (`Int`), `version` (`Int`), `nightdog_enabled` (`Boolean`), `timestamp` (`Long`)

Common `code` values: `OK`, `STARTING`, `ALREADY_RUNNING`, `ALREADY_STOPPED`, `DISABLED`, `INTENTS_DISABLED`, `UNAUTHORIZED`, `KEY_NOT_FOUND`, `KEY_DISABLED`, `SIGNATURE_MISMATCH`, `PACKAGE_MISMATCH`, `INVALID_SIGNATURE`, `INVALID_CHALLENGE`, `REPLAY_DETECTED`, `TIMESTAMP_SKEW`, `HMAC_REQUIRED`, `SCOPE_DENIED`, `RATE_LIMITED`, `INVALID_COMMAND`, `ROOT_UNAVAILABLE`.

## Source files

- `manager/src/main/java/moe/shizuku/manager/control/ControlProtocol.kt`
- `manager/src/main/java/moe/shizuku/manager/control/ControlCrypto.kt`
- `manager/src/main/java/moe/shizuku/manager/control/ControlPolicyStore.kt`
- `manager/src/main/java/moe/shizuku/manager/control/ControlSecurityEngine.kt`
- `manager/src/main/java/moe/shizuku/manager/control/ControlCommandExecutor.kt`
- `manager/src/main/java/moe/shizuku/manager/control/NightControlProvider.kt`
- `manager/src/main/java/moe/shizuku/manager/control/NightControlReceiver.kt`
- `manager/src/main/java/moe/shizuku/manager/control/ControlAccessRequestActivity.kt`
- `manager/src/main/java/moe/shizuku/manager/control/ControlSettingsContent.kt`

## Offline restart

With [Offline restart](offline-restart.md) enabled, a restart resolving to ADB
uses the live shell session when possible. While parked, an ADB start or
restart resumes the session and stop releases it. Existing authorization
scopes still apply. Entering standby requires the manager UI.

The response field `offline_phase` can be `idle`, `stopping`, `standby`,
`starting`, `expired` or `failed`. The `running` field still reports the
server state. Check status again after a start request.

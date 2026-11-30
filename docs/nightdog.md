# NightDog Watchdog

NightDog is an optional **in-server** watchdog embedded directly inside `shizuku_server`. It detects main-thread stalls and recovers died system service binders while the server process is alive.

> **Scope & limitations:** NightDog runs strictly inside `shizuku_server` — it is **not** an external OS-level supervisor or process reviver. If `shizuku_server` is terminated externally (OOM killer, disabling USB debugging, `Shizuku.exit()`, or device reboot), NightDog terminates with it and cannot restart the server on its own. For external restarts, use **Start on boot** or [Automation and Intents](automation-and-intents.md).

## Architecture

1. **In-server watchdog (`NightDog`)**
   - **Heartbeat monitor:** `ShizukuService` calls `NightDog.beat()` on the main `Looper` every `5 s`. A background `HandlerThread` checks freshness against a `60 s` threshold. If the main thread stalls, it logs the stack trace and terminates `shizuku_server` so `rust/starter` respawns it.
   - **System service recovery:** Watches `package`, `activity`, `user`, `appops`, and optional `permissionmgr` via `IBinder.linkToDeath` plus periodic `pingBinder()` polls. Failed bindings retry with exponential backoff (`2 s` → `60 s`, max `10` attempts).
   - **Recovery hook (`onServiceRecovered`):** Clears `Android17Compat` caches, re-registers `BinderSender` observers, reconciles grants, and re-dispatches Binders under the active `UserAccessPolicy`. Fatal faults are recorded to Debug Logs.
2. **Manager client (`NightDogClient`)**
   - Syncs the toggle state with `shizuku_server` when the Binder connects and displays live telemetry (`boundServicesCount`, `totalRebinds`, `beatCount`, `uptimeMs`) in **Settings → Lab Features**.
   - Can also be toggled via [Automation and Intents](automation-and-intents.md) (`nightdog_enable` / `nightdog_disable`), and is paused automatically on `stop` when `pause_nightdog=true`.

## Defaults

| Parameter | Value |
| :--- | :--- |
| Heartbeat interval | `5 s` |
| Stall timeout | `60 s` |
| Fallback `pingBinder()` poll | `60 s` |
| Rebind backoff | `2 s` – `60 s` (exponential) |
| Max rebind attempts | `10` |
| Starter crash-counter reset | `60 s` stable uptime |

## Source files

- `nightdog/src/main/java/rikka/shizuku/nightdog/NightDog.kt`
- `server/src/main/java/rikka/shizuku/server/ShizukuService.kt`
- `rust/starter/src/main.rs`
- `manager/src/main/java/moe/shizuku/manager/nightdog/NightDogClient.kt`

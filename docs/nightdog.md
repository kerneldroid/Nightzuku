# NightDog Watchdog

NightDog is an optional two-layer watchdog for Nightzuku:

1. **In-server watchdog (`NightDog` inside `shizuku_server`)**
   - **Heartbeat monitor:** `ShizukuService` calls `NightDog.beat()` on the main `Looper` every `5 s`. A background `HandlerThread` checks freshness against a `60 s` threshold. On stall, it logs the main-thread stack trace and terminates `shizuku_server` so `rust/starter` respawns it.
   - **System service recovery:** Watches `package`, `activity`, `user`, `appops`, and optional `permissionmgr` via `IBinder.linkToDeath` plus periodic `pingBinder()` polls. Failed bindings retry with exponential backoff (`2 s` → `60 s`, max `10` attempts).
   - **Recovery hook (`onServiceRecovered`):** Clears `Android17Compat` caches, re-registers `BinderSender` observers, reconciles grants, and re-dispatches Binders under the active `UserAccessPolicy`. Fatal faults are recorded to Debug Logs.
2. **Manager-side supervisor (`NightDogClient` in `:manager`)**
   - Syncs the toggle state with `shizuku_server` when the Binder connects and displays live telemetry (`boundServicesCount`, `totalRebinds`, `beatCount`, `uptimeMs`) in **Settings → Lab Features**.
   - **Bounded external auto-revive:** When NightDog is enabled and the server Binder dies unexpectedly (for example, OOM killer or `adbd` reset — **not** an intentional stop via UI or `stop` intent), `NightDogClient` attempts a bounded restart (`15 s` cooldown, max `3` consecutive attempts) using the configured launch method (Root or `DirectBootStartService`).
   - Can also be toggled via [Automation and Intents](automation-and-intents.md) (`nightdog_enable` / `nightdog_disable`), and is paused automatically on `stop` when `pause_nightdog=true`.

> **Note:** Manager-side auto-revive works while the Nightzuku manager process is alive or receives Binder death callbacks. If Android aggressively kills both `shizuku_server` and the manager app, use **Start on boot** or [Automation and Intents](automation-and-intents.md).

## Defaults

| Parameter | Value |
| :--- | :--- |
| Heartbeat interval | `5 s` |
| Stall timeout | `60 s` |
| Fallback `pingBinder()` poll | `60 s` |
| Rebind backoff | `2 s` – `60 s` (exponential) |
| Max rebind attempts | `10` |
| Starter crash-counter reset | `60 s` stable uptime |
| Manager auto-revive cooldown / cap | `15 s` / `3` consecutive attempts |

## Source files

- `nightdog/src/main/java/rikka/shizuku/nightdog/NightDog.kt`
- `server/src/main/java/rikka/shizuku/server/ShizukuService.kt`
- `rust/starter/src/main.rs`
- `manager/src/main/java/moe/shizuku/manager/nightdog/NightDogClient.kt`

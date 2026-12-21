# NightDog Watchdog

NightDog is an optional two-layer watchdog for Nightzuku:

1. **In-server watchdog (`NightDog` inside `shizuku_server`)**
   - **Heartbeat monitor:** `ShizukuService` calls `NightDog.beat()` on the main `Looper` every `5 s`. A separate timer checks the `60 s` deadline using uptime, so a blocking service lookup or ping cannot delay it. Deep sleep does not count toward a stall. On stall, it logs the main-thread stack trace and terminates `shizuku_server` so `rust/starter` respawns it.
   - **System service recovery:** Watches `package`, `activity`, `user`, `appops`, and optional `permissionmgr` via `IBinder.linkToDeath` plus periodic `pingBinder()` polls. Failed bindings retry with exponential backoff (`2 s` → `60 s`, max `10` attempts).
   - **Recovery hook (`onServiceRecovered`):** Clears `Android17Compat` caches, re-registers `BinderSender` observers, reconciles grants, and re-dispatches Binders under the active `UserAccessPolicy`. Fatal faults go to the local Debug Logs spool without calling ActivityManager. The next server reads the spool. Each run owns its service bindings, retry queue and counters.
2. **Manager-side supervisor (`NightDogClient` in `:manager`)**
   - Syncs the toggle state with `shizuku_server` when the Binder connects and displays live telemetry (`boundServicesCount`, `totalRebinds`, `beatCount`, `uptimeMs`) in **Settings → Lab Features**.
   - **Bounded recovery.** After an unexpected Binder death, the manager waits at least `8 s`. The native supervisor normally restarts the server after `5 s`. If either the legacy or native Binder is alive, the manager leaves it alone.
   - **OEM cleanup.** When the OS removes the entire `adbd` cgroup, both the server and its native parent may disappear. The surviving manager can request one launch for that disconnect using the configured root or ADB path. ADB still needs a usable authorized connection and an allowed foreground service or scheduler job. The manager cannot restore a connection that requires user authorization.
   - **Cancellation.** A reconnect, a manual stop (including a `stop` command during the grace period), or disabling NightDog invalidates pending recovery. The ADB service and scheduler recheck the request before issuing the starter command. Already issued commands cannot be recalled. See [Automation and Intents](automation-and-intents.md) for the `nightdog` scope.

Recovery needs a manager process that observed the disconnect. If Android kills both processes and the manager, no recovery request survives. NightDog does not add a persistent service or a polling loop in the manager.

## Defaults

| Parameter | Value |
| :--- | :--- |
| Heartbeat interval | `5 s` |
| Stall timeout | `60 s` |
| Fallback `pingBinder()` poll | `60 s` |
| Rebind backoff | `2 s` – `60 s` (exponential) |
| Max rebind attempts | `10` |
| Starter crash-counter reset | `60 s` stable uptime |
| Manager grace period / cooldown | `8 s` / `15 s` between attempts |
| Manager attempt limit | `3` dispatches across short-lived connections, reset after `60 s` connected |
| Starter launch confirmation | Up to `15 s` for the initial child PID and close-on-exec pipe closure. Binder readiness is checked separately. |

## Source files

- `nightdog/src/main/java/rikka/shizuku/nightdog/NightDog.kt`
- `server/src/main/java/rikka/shizuku/server/ShizukuService.kt`
- `rust/starter/src/main.rs`
- `manager/src/main/java/moe/shizuku/manager/nightdog/NightDogClient.kt`

# Offline restart

Open **Settings → Startup → ADB options → Offline restart** on a phone or tablet.
On TV and Wear OS, choose **Offline restart** in Settings. The default is **Disabled**.

Start Nightzuku with an authorized computer or Wireless debugging. Once the ADB
server is running, its owner can use the following actions without a network
connection. Root starts keep their existing controls.

| Setting | Home actions |
| --- | --- |
| Disabled | Normal start and stop |
| Restart only | Restart the ADB server immediately |
| Standby | Restart immediately or stop the server and resume later |

Standby retains a shell process. Choose 15 minutes, 1 hour, 6 hours, or the
remaining lifetime of the session. **End session** discards the opportunity to
resume. **Stop Nightzuku** on a running server still performs a full stop.
Changing the setting while parked ends the current session.

The manager process must stay alive during standby. Closing the screen is fine,
but Android can reclaim a cached process. Reboot, force-stop, supervisor death
or an APK replacement can end the session. Start normally if that happens.
Offline restart never enables TCP mode or supplies a new ADB authorization.

## Implementation

- The shell supervisor creates two anonymous pipes per server generation.
  Only the client ends cross exec. The server marks both close-on-exec before
  accepting work. A channel setup failure leaves ordinary startup available.
- The manager prepares through Binder before committing a planned exit. Both
  calls check the designated manager UID and revalidate the signing identity.
  Only the latest ticket is valid, once, for ten seconds.
- The server stops NightDog, initiates user-service cleanup and shuts down its
  execution endpoint. In-memory grants are discarded. Persisted timers keep
  their original deadlines.
- The supervisor distinguishes planned exits 76–80 from stop (0), missing
  manager (50), APK handoff (75) and crash recovery. It acknowledges the exit
  after waitpid. A boot-time clock includes sleep without waking the device.
- The manager can only resume or release. EOF, timeout or malformed input ends
  the wait. The supervisor reacquires the startup lock and checks the APK identity
  before forking. A successful resume requires a different live ADB Binder.
- Ordinary ADB recovery jobs yield while an offline transition is active.
  No new exported component, network listener or stored session secret is used.

## Device checks

1. Compare a USB start and a paired wireless start. Disconnect and restart twice.
   Verify a fresh server PID and Binder each time. Check the existing ADB settings.
2. Enter standby with NightDog enabled. Wait beyond the recovery grace period.
   Check that clients cannot submit work, then resume and reconnect a client.
3. Repeat with normal stop, end session, manager force-stop and an expired timer.
   No case should restore a deliberately ended session.
4. Try concurrent restart and stop, an app update, a secondary profile and an
   unprivileged Binder caller. Check that no duplicate server or usable stale
   channel remains. Test under enforcing SELinux on each target firmware.
5. Verify D-pad focus after closing the TV selector, small round watch scrolling,
   the standby deadline and both phone layouts. Test with legacy client access off.

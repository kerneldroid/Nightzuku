# Googlebook and headless Android users

Googlebook compatibility is experimental on `dev`. The debug build and automated tests passed. The project has no physical Googlebook available, so pairing, startup, and app access still need on-device verification.

Googlebook systems using Android’s Headless System User Mode reserve user 0 for system services. Nightzuku gets the designated main user from Android, falling back to the lowest-ID full non-profile admin user when Android has no main user set, and uses that user for manager discovery, Binder delivery, app permission prompts, UserService startup, and the shell client.

Install Nightzuku in the main Android user. Start it through the device’s supported, authorized ADB connection. For Wireless debugging, use Android’s pairing screen before starting the service. Start on boot uses the same authorization requirements and depends on whether the system restores wireless debugging after a restart.

Nightzuku keeps the paired TLS connection on headless systems. The app leaves legacy TCP switching unavailable there, since switching transports can interrupt debugging on Googlebook. Availability of Wireless debugging and other ADB transports depends on the device and its management policy.

App access still requires a grant. The headless system user does not receive client access. A work profile must be enabled in Nightzuku’s access policy and belong to the designated main user for the manager to display its permission prompt. Other users do not inherit manager privileges. On an ADB-started server, `rish` from an already authorized ADB shell can attach under the same shell UID.

## References

- [Android multi-user model](https://source.android.com/docs/devices/admin/multi-user)
- [AOSP UserManager service](https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/pm/UserManagerService.java)
- [AOSP user shell commands](https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/pm/UserManagerServiceShellCommand.java)
- [Shevery PR #416](https://github.com/HmnDev-Tech/shevery/pull/416), used as a reference for the affected form factor and transport behavior

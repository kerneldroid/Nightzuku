# Android TV Support

When `EnvironmentUtils.isTV(context)` is true, `:manager` routes Activities to dedicated `androidx.tv.material3` (`TvShizukuTheme`) screens instead of scaling phone layouts.

## Screen routing

| Screen | Phone | Android TV |
| :--- | :--- | :--- |
| Home | `PhoneHomeScreen` (`HomeCards.kt`) | `TVHomeScreen.kt` |
| Authorized apps | `ApplicationManagementActivity` | `TvApplicationManagementScreen.kt` |
| Settings | `SettingsActivity` (grouped categories) | `TvSettingsScreen.kt` (two-pane D-pad layout) |
| Lab Features | `LabFeaturesActivity` | `TvLabMenuScreen.kt` |
| ADB Pairing & Starter | `PairingGuideScreen`, `StarterActivity` | `TvAdbPairingTutorialScreen.kt`, `TvStarterScreen.kt` |
| Shell guide | `ShellGuideScreen.kt` | `TvShellTutorialScreen.kt` |

## Behavior and theming

- **Navigation:** Explicit D-pad focus traversal across `TvSurface` controls with standard Back-key handling and `TvDialog` overlays.
- **Dynamic color:** Supported on Android 12+ (API 31+), toggleable in Settings.
- **Black night theme:** Pure black (`#000000`) surface override for dark-room / OLED displays.
- **Verification target:** Package `kerneldroid.nightzuku` on Android TV 16 (`screenshots/tv/`).

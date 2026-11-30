# Wear OS Compatibility

`:manager` detects Wear OS at runtime via `EnvironmentUtils.isWatch(context)` (`UiModeManager.currentModeType`) and does not declare `android.hardware.type.watch` in the manifest.

## Supported versions

| Wear OS | Android | API | Status |
| :--- | :--- | :--- | :--- |
| Legacy | 7.1 – 14 | 25 – 34 | Supported via `Android17Compat` dynamic dispatch |
| Wear OS 5.1 | 15 | 35 | Supported |
| Wear OS 6 / 6.1 | 16 | 36 / 36.1 | Supported |
| Wear OS 7 | 17 | 37 | Supported (emulator-verified) |

## UI and theming

- **Framework:** `androidx.wear.compose:compose-material3` (`WearShizukuTheme`, `TransformingLazyColumn`, `WearAlertDialog`).
- **Screens:** `WearHomeScreen.kt`, `WearApplicationManagementScreen.kt`, `WearSettingsScreen.kt`, `WearStarterScreen.kt`, and the watch branch of `LabFeaturesActivity.kt`.
- **Theming:** Dynamic color (`WearDynamicColorScheme`) on API 31+ with optional true-black (`#000000`) OLED background.

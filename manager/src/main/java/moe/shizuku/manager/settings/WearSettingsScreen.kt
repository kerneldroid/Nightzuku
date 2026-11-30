package moe.shizuku.manager.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Icon as WearIcon
import androidx.wear.compose.material3.SwitchButton as WearSwitchButton
import androidx.wear.compose.material3.Text as WearText
import androidx.wear.compose.material3.TitleCard as WearTitleCard
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.WearScreenScaffold
import moe.shizuku.manager.ui.compose.WearScreenTitle

@Composable
fun WearSettingsScreen(
    startOnBoot: Boolean,
    onStartOnBootChange: (Boolean) -> Unit,
    adbTcpMode: Boolean,
    onAdbTcpModeChange: (Boolean) -> Unit,
    adbTcpPort: Int,
    disableWifiAdbAfterStart: Boolean,
    onDisableWifiAdbAfterStartChange: (Boolean) -> Unit,
    disableUsbAdbOnStop: Boolean,
    onDisableUsbAdbOnStopChange: (Boolean) -> Unit,
    automationEnabled: Boolean,
    onAutomationEnabledChange: (Boolean) -> Unit,
    serverRunning: Boolean,
    accessPaused: Boolean,
    onAccessPausedChange: (Boolean) -> Unit,
    languageSummary: String,
    onLanguageClick: () -> Unit,
    nightModeSummary: String,
    onNightModeClick: () -> Unit,
    blackNightTheme: Boolean,
    onBlackNightThemeChange: (Boolean) -> Unit,
    useSystemColor: Boolean,
    onUseSystemColorChange: (Boolean) -> Unit,
    onLabFeaturesClick: () -> Unit
) {
    val startOnBootTitle = stringResource(R.string.settings_start_on_boot)
    val adbTcpTitle = stringResource(R.string.settings_adb_tcp_mode_title)
    val adbTcpSummary = "tcpip:$adbTcpPort"
    val disableWifiTitle = stringResource(R.string.settings_adb_disable_wifi_after_start_title)
    val disableUsbTitle = stringResource(R.string.settings_adb_disable_usb_on_stop_title)
    val automationTitle = stringResource(R.string.settings_automation)
    val pauseAccessTitle = stringResource(R.string.settings_security_pause_access_title)
    val languageTitle = stringResource(R.string.settings_language)
    val nightModeTitle = stringResource(rikka.core.R.string.dark_theme)
    val blackThemeTitle = stringResource(R.string.settings_black_night_theme)
    val systemColorTitle = stringResource(R.string.settings_use_system_color)
    val labFeaturesTitle = stringResource(R.string.lab_features_title)

    val transformationSpec = rememberTransformationSpec()

    WearScreenScaffold { state ->
        TransformingLazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 40.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                WearScreenTitle(icon = Icons.Rounded.RestartAlt, title = stringResource(R.string.settings_title))
            }

            item {
                WearSwitchButton(
                    checked = startOnBoot,
                    onCheckedChange = onStartOnBootChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(startOnBootTitle) },
                    icon = { WearIcon(Icons.Rounded.RestartAlt, contentDescription = null) }
                )
            }

            item {
                WearSwitchButton(
                    checked = adbTcpMode,
                    onCheckedChange = onAdbTcpModeChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(adbTcpTitle) },
                    secondaryLabel = { WearText(adbTcpSummary) },
                    icon = { WearIcon(Icons.Rounded.Terminal, contentDescription = null) }
                )
            }

            item {
                WearSwitchButton(
                    checked = disableWifiAdbAfterStart,
                    onCheckedChange = onDisableWifiAdbAfterStartChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(disableWifiTitle) },
                    icon = { WearIcon(Icons.Rounded.Code, contentDescription = null) }
                )
            }

            item {
                WearSwitchButton(
                    checked = disableUsbAdbOnStop,
                    onCheckedChange = onDisableUsbAdbOnStopChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(disableUsbTitle) },
                    icon = { WearIcon(Icons.Rounded.Code, contentDescription = null) }
                )
            }

            item {
                WearSwitchButton(
                    checked = automationEnabled,
                    onCheckedChange = onAutomationEnabledChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(automationTitle) },
                    icon = { WearIcon(Icons.Rounded.Terminal, contentDescription = null) }
                )
            }

            if (serverRunning) {
                item {
                    WearSwitchButton(
                        checked = accessPaused,
                        onCheckedChange = onAccessPausedChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        label = { WearText(pauseAccessTitle) },
                        icon = { WearIcon(Icons.Rounded.Shield, contentDescription = null) }
                    )
                }
            }

            item {
                WearTitleCard(
                    onClick = onLanguageClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    title = { WearText(languageTitle) },
                    subtitle = { WearText(languageSummary) }
                )
            }

            item {
                WearTitleCard(
                    onClick = onNightModeClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    title = { WearText(nightModeTitle) },
                    subtitle = { WearText(nightModeSummary) }
                )
            }

            item {
                WearSwitchButton(
                    checked = blackNightTheme,
                    onCheckedChange = onBlackNightThemeChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(blackThemeTitle) },
                    icon = { WearIcon(Icons.Rounded.DarkMode, contentDescription = null) }
                )
            }

            item {
                WearSwitchButton(
                    checked = useSystemColor,
                    onCheckedChange = onUseSystemColorChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    label = { WearText(systemColorTitle) },
                    icon = { WearIcon(Icons.Rounded.Palette, contentDescription = null) }
                )
            }

            item {
                WearTitleCard(
                    onClick = onLabFeaturesClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    title = { WearText(labFeaturesTitle) }
                )
            }

        }
    }
}

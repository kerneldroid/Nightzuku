@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.settings

import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.label
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvSettingsClickRow
import moe.shizuku.manager.ui.compose.TvSettingsToggleRow
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout

@Composable
fun TvSettingsScreen(
    onOfflineClick: () -> Unit,
    onNavigateUp: () -> Unit,
    startOnBoot: Boolean,
    onStartOnBootChange: (Boolean) -> Unit,
    isRooted: Boolean,
    bootLaunchMethod: Int,
    bootDiscoveryTimeoutSec: Int,
    bootMaxRetries: Int,
    bootFallbackNotification: Boolean,
    onBootMethodClick: () -> Unit,
    onBootTimeoutClick: () -> Unit,
    onBootRetriesClick: () -> Unit,
    onBootFallbackNotificationChange: (Boolean) -> Unit,
    adbTcpMode: Boolean,
    onAdbTcpModeChange: (Boolean) -> Unit,
    adbTcpPort: Int,
    onAdbTcpPortClick: () -> Unit,
    disableWifiAdbAfterStart: Boolean,
    onDisableWifiAdbAfterStartChange: (Boolean) -> Unit,
    disableUsbAdbOnStop: Boolean,
    onDisableUsbAdbOnStopChange: (Boolean) -> Unit,
    automationEnabled: Boolean,
    onAutomationEnabledChange: (Boolean) -> Unit,
    automationAllowIntents: Boolean,
    onAutomationAllowIntentsChange: (Boolean) -> Unit,
    automationRequireHmac: Boolean,
    onAutomationRequireHmacChange: (Boolean) -> Unit,
    onAutomationReloadClick: () -> Unit,
    serverRunning: Boolean,
    securityPolicy: SecurityPolicyState,
    onSecurityPauseChange: (Boolean) -> Unit,
    onSecurityBlockIsolatedChange: (Boolean) -> Unit,
    onSecurityLegacyWireChange: (Boolean) -> Unit,
    onSecurityWorkProfileChange: (Boolean) -> Unit,
    onSecuritySecondaryUsersChange: (Boolean) -> Unit,
    adminStatus: moe.shizuku.manager.admin.DeviceAdminRecovery.AdminStatus,
    canTransferOwnership: Boolean,
    onRevokeAdminClick: () -> Unit,
    onTransferOwnershipClick: () -> Unit,
    languageSummary: String,
    onLanguageClick: () -> Unit,
    nightSummary: String,
    onNightModeClick: () -> Unit,
    blackNightTheme: Boolean,
    onBlackNightThemeChange: (Boolean) -> Unit,
    useSystemColor: Boolean,
    onUseSystemColorChange: (Boolean) -> Unit,
    onLabFeaturesClick: () -> Unit,
    isDialogOpen: Boolean = false
) {
    val initialFocusRequester = remember { FocusRequester() }
    val offline by OfflineRestart.state.collectAsState()
    val offlineFocus = remember { FocusRequester() }
    val bootMethodFocusRequester = remember { FocusRequester() }
    val bootTimeoutFocusRequester = remember { FocusRequester() }
    val bootRetriesFocusRequester = remember { FocusRequester() }
    val tcpPortFocusRequester = remember { FocusRequester() }
    val revokeAdminFocusRequester = remember { FocusRequester() }
    val transferOwnershipFocusRequester = remember { FocusRequester() }
    val languageFocusRequester = remember { FocusRequester() }
    val nightModeFocusRequester = remember { FocusRequester() }

    var lastDialogTrigger by remember { mutableStateOf<FocusRequester?>(null) }

    LaunchedEffect(Unit) {
        runCatching { initialFocusRequester.requestFocus() }
    }

    LaunchedEffect(isDialogOpen) {
        if (!isDialogOpen) {
            val target = lastDialogTrigger
            if (target != null) {
                runCatching { target.requestFocus() }
                lastDialogTrigger = null
            }
        }
    }

    val bootMethodSummary = when {
        bootLaunchMethod == LaunchMethod.ROOT && isRooted ->
            stringResource(R.string.settings_boot_method_root)
        !isRooted ->
            stringResource(R.string.settings_boot_method_wireless_only_summary)
        else ->
            stringResource(R.string.settings_boot_method_wireless)
    }

    val statusAccentColor = if (serverRunning && securityPolicy.accessPaused) {
        TvMaterialTheme.colorScheme.error
    } else {
        TvMaterialTheme.colorScheme.onSurfaceVariant
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.settings_title),
        subtitle = stringResource(R.string.app_name),
        headerIcon = R.drawable.ic_action_settings_24dp,
        statusAccentColor = statusAccentColor,
        sidebarContent = {
            TvBackButton(onClick = onNavigateUp)
        }
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                TvSectionHeader(text = stringResource(R.string.settings_startup))
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_start_on_boot),
                    summary = stringResource(R.string.settings_start_on_boot_summary),
                    checked = startOnBoot,
                    onCheckedChange = onStartOnBootChange,
                    icon = R.drawable.ic_server_restart,
                    modifier = Modifier.focusRequester(initialFocusRequester)
                )
            }
            item {
                TvSettingsClickRow(
                    title = stringResource(R.string.settings_boot_method_title),
                    summary = bootMethodSummary,
                    enabled = startOnBoot,
                    icon = if (bootLaunchMethod == LaunchMethod.ROOT && isRooted) {
                        R.drawable.ic_root_24dp
                    } else {
                        R.drawable.ic_wadb_24
                    },
                    modifier = Modifier.focusRequester(bootMethodFocusRequester),
                    onClick = {
                        lastDialogTrigger = bootMethodFocusRequester
                        onBootMethodClick()
                    }
                )
            }

            if (startOnBoot && !(bootLaunchMethod == LaunchMethod.ROOT && isRooted)) {
                item {
                    TvSectionHeader(
                        text = stringResource(R.string.settings_startup_wireless_options),
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
                item {
                    TvSettingsClickRow(
                        title = stringResource(R.string.settings_boot_timeout_title),
                        summary = stringResource(R.string.settings_boot_timeout_summary, bootDiscoveryTimeoutSec),
                        icon = R.drawable.ic_wadb_24,
                        modifier = Modifier.focusRequester(bootTimeoutFocusRequester),
                        onClick = {
                            lastDialogTrigger = bootTimeoutFocusRequester
                            onBootTimeoutClick()
                        }
                    )
                }
                item {
                    TvSettingsClickRow(
                        title = stringResource(R.string.settings_boot_retries_title),
                        summary = stringResource(R.string.settings_boot_retries_summary, bootMaxRetries),
                        icon = R.drawable.ic_server_restart,
                        modifier = Modifier.focusRequester(bootRetriesFocusRequester),
                        onClick = {
                            lastDialogTrigger = bootRetriesFocusRequester
                            onBootRetriesClick()
                        }
                    )
                }
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_boot_fallback_notification_title),
                        summary = stringResource(R.string.settings_boot_fallback_notification_summary),
                        checked = bootFallbackNotification,
                        onCheckedChange = onBootFallbackNotificationChange,
                        icon = R.drawable.ic_outline_notifications_active_24
                    )
                }
            }

            item {
                TvSectionHeader(
                    text = stringResource(R.string.settings_adb_options_section),
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            item {
                TvSettingsClickRow(
                    title = stringResource(R.string.offline_title),
                    summary = stringResource(offline.mode.label),
                    icon = R.drawable.ic_server_restart,
                    modifier = Modifier.focusRequester(offlineFocus),
                    onClick = {
                        lastDialogTrigger = offlineFocus
                        onOfflineClick()
                    }
                )
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_adb_tcp_mode_title),
                    summary = stringResource(R.string.settings_adb_tcp_mode_summary, adbTcpPort),
                    checked = adbTcpMode,
                    onCheckedChange = onAdbTcpModeChange,
                    icon = R.drawable.ic_wadb_24
                )
            }
            if (adbTcpMode) {
                item {
                    TvSettingsClickRow(
                        title = stringResource(R.string.settings_adb_tcp_port_title),
                        summary = adbTcpPort.toString(),
                        icon = R.drawable.ic_terminal_24,
                        modifier = Modifier.focusRequester(tcpPortFocusRequester),
                        onClick = {
                            lastDialogTrigger = tcpPortFocusRequester
                            onAdbTcpPortClick()
                        }
                    )
                }
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_adb_disable_wifi_after_start_title),
                    summary = stringResource(R.string.settings_adb_disable_wifi_after_start_summary),
                    checked = disableWifiAdbAfterStart,
                    onCheckedChange = onDisableWifiAdbAfterStartChange,
                    icon = R.drawable.ic_wadb_24
                )
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_adb_disable_usb_on_stop_title),
                    summary = stringResource(R.string.settings_adb_disable_usb_on_stop_summary),
                    checked = disableUsbAdbOnStop,
                    onCheckedChange = onDisableUsbAdbOnStopChange,
                    icon = R.drawable.ic_adb_24dp
                )
            }

            item {
                TvSectionHeader(
                    text = stringResource(R.string.settings_automation),
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_automation),
                    summary = stringResource(R.string.settings_category_automation_summary),
                    checked = automationEnabled,
                    onCheckedChange = onAutomationEnabledChange,
                    icon = R.drawable.ic_terminal_24
                )
            }
            if (automationEnabled) {
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_automation_allow_intents_title),
                        summary = stringResource(R.string.settings_automation_allow_intents_summary),
                        checked = automationAllowIntents,
                        onCheckedChange = onAutomationAllowIntentsChange,
                        icon = R.drawable.ic_baseline_link_24
                    )
                }
                if (automationAllowIntents) {
                    item {
                        TvSettingsToggleRow(
                            title = stringResource(R.string.settings_automation_require_hmac_title),
                            summary = stringResource(R.string.settings_automation_require_hmac_summary),
                            checked = automationRequireHmac,
                            onCheckedChange = onAutomationRequireHmacChange,
                            icon = R.drawable.ic_shield_24
                        )
                    }
                }
                item {
                    TvSettingsClickRow(
                        title = stringResource(R.string.settings_automation_action_reload),
                        summary = stringResource(R.string.settings_category_automation_summary),
                        icon = R.drawable.ic_server_restart,
                        onClick = onAutomationReloadClick
                    )
                }
            }

            if (serverRunning || adminStatus.isActive) {
                item {
                    TvSectionHeader(
                        text = stringResource(R.string.settings_security),
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }
            }
            if (serverRunning) {
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_security_pause_access_title),
                        summary = stringResource(R.string.settings_security_pause_access_summary),
                        checked = securityPolicy.accessPaused,
                        onCheckedChange = onSecurityPauseChange,
                        icon = R.drawable.ic_shield_24
                    )
                }
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_security_block_isolated_title),
                        summary = stringResource(R.string.settings_security_block_isolated_summary),
                        checked = securityPolicy.blockIsolatedProfiles,
                        onCheckedChange = onSecurityBlockIsolatedChange,
                        icon = R.drawable.ic_shield_24
                    )
                }
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_security_legacy_wire_title),
                        summary = stringResource(R.string.settings_security_legacy_wire_summary),
                        checked = securityPolicy.allowLegacyWire,
                        onCheckedChange = onSecurityLegacyWireChange,
                        icon = R.drawable.ic_baseline_link_24
                    )
                }
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_security_allow_work_profile_title),
                        summary = stringResource(R.string.settings_security_allow_work_profile_summary),
                        checked = securityPolicy.allowWorkProfile,
                        onCheckedChange = onSecurityWorkProfileChange,
                        icon = R.drawable.ic_system_icon
                    )
                }
                item {
                    TvSettingsToggleRow(
                        title = stringResource(R.string.settings_security_allow_secondary_users_title),
                        summary = stringResource(R.string.settings_security_allow_secondary_users_summary),
                        checked = securityPolicy.allowSecondaryUsers,
                        onCheckedChange = onSecuritySecondaryUsersChange,
                        icon = R.drawable.ic_system_icon
                    )
                }
            }
            if (adminStatus.isActive) {
                item {
                    TvSettingsClickRow(
                        title = stringResource(adminRevokeTitleRes(adminStatus.role)),
                        summary = stringResource(adminRevokeSummaryRes(adminStatus.role)),
                        icon = R.drawable.ic_warning_24,
                        modifier = Modifier.focusRequester(revokeAdminFocusRequester),
                        onClick = {
                            lastDialogTrigger = revokeAdminFocusRequester
                            onRevokeAdminClick()
                        }
                    )
                }
                if (canTransferOwnership) {
                    item {
                        TvSettingsClickRow(
                            title = stringResource(R.string.settings_device_admin_transfer_title),
                            summary = stringResource(R.string.settings_device_admin_transfer_summary),
                            icon = R.drawable.ic_shield_24,
                            modifier = Modifier.focusRequester(transferOwnershipFocusRequester),
                            onClick = {
                                lastDialogTrigger = transferOwnershipFocusRequester
                                onTransferOwnershipClick()
                            }
                        )
                    }
                }
            }

            item {
                TvSectionHeader(
                    text = stringResource(R.string.settings_language),
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            item {
                TvSettingsClickRow(
                    title = stringResource(R.string.settings_language),
                    summary = languageSummary,
                    icon = R.drawable.ic_outline_translate_24,
                    modifier = Modifier.focusRequester(languageFocusRequester),
                    onClick = {
                        lastDialogTrigger = languageFocusRequester
                        onLanguageClick()
                    }
                )
            }

            item {
                TvSectionHeader(
                    text = stringResource(R.string.settings_user_interface),
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            item {
                TvSettingsClickRow(
                    title = stringResource(rikka.core.R.string.dark_theme),
                    summary = nightSummary,
                    icon = R.drawable.ic_outline_dark_mode_24,
                    modifier = Modifier.focusRequester(nightModeFocusRequester),
                    onClick = {
                        lastDialogTrigger = nightModeFocusRequester
                        onNightModeClick()
                    }
                )
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_black_night_theme),
                    summary = stringResource(R.string.settings_black_night_theme_summary),
                    checked = blackNightTheme,
                    onCheckedChange = onBlackNightThemeChange,
                    icon = R.drawable.ic_outline_dark_mode_24
                )
            }
            item {
                TvSettingsToggleRow(
                    title = stringResource(R.string.settings_use_system_color),
                    checked = useSystemColor,
                    onCheckedChange = onUseSystemColorChange,
                    icon = R.drawable.ic_outline_light_mode_24
                )
            }

            item {
                TvSectionHeader(
                    text = stringResource(R.string.lab_features_title),
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
            item {
                TvSettingsClickRow(
                    title = stringResource(R.string.lab_features_title),
                    summary = stringResource(R.string.lab_features_summary),
                    icon = R.drawable.ic_code_24dp,
                    onClick = onLabFeaturesClick
                )
            }
        }
    }
}

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.settings

import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.OfflineMode
import moe.shizuku.manager.session.label
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.control.ControlPolicyStore
import moe.shizuku.manager.control.ControlSettingsContent
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.ui.compose.AnimatedScreenContent
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.SettingsSection
import moe.shizuku.manager.ui.compose.SettingsSwitchItem
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.ui.compose.TvShizukuTheme
import moe.shizuku.manager.ui.compose.WearShizukuTheme
import moe.shizuku.manager.utils.EnvironmentUtils

@Composable
internal fun PhoneSettingsContent(
    state: SettingsUiState,
    phoneRoute: PhoneSettingsRoute,
    onPhoneRouteChange: (PhoneSettingsRoute) -> Unit,
    nightSummary: String,
    languageSummary: String,
    contributors: String,
    onNavigateUp: () -> Unit,
    onOpenLabFeatures: () -> Unit,
    onOpenTranslationUrl: () -> Unit
) {
    ShizukuExpressiveTheme {
        BackHandler(enabled = phoneRoute != PhoneSettingsRoute.Root) {
            onPhoneRouteChange(PhoneSettingsRoute.Root)
        }

        AnimatedScreenContent(
            targetState = phoneRoute,
            label = "settingsPhoneRoute",
            depth = { it.depth }
        ) { route ->
            when (route) {
                is PhoneSettingsRoute.Root -> {
                    PhoneSettingsRootScreen(
                        state = state,
                        nightSummary = nightSummary,
                        languageSummary = languageSummary,
                        onNavigateUp = onNavigateUp,
                        onSelectCategory = { onPhoneRouteChange(PhoneSettingsRoute.Category(it)) },
                        onOpenLabFeatures = onOpenLabFeatures
                    )
                }

                is PhoneSettingsRoute.Category -> {
                    PhoneSettingsCategoryScreen(
                        category = route.category,
                        state = state,
                        nightSummary = nightSummary,
                        languageSummary = languageSummary,
                        contributors = contributors,
                        onNavigateUp = { onPhoneRouteChange(PhoneSettingsRoute.Root) },
                        onOpenTranslationUrl = onOpenTranslationUrl
                    )
                }
            }
        }
    }
}

@Composable
private fun PhoneSettingsRootScreen(
    state: SettingsUiState,
    nightSummary: String,
    languageSummary: String,
    onNavigateUp: () -> Unit,
    onSelectCategory: (SettingsCategory) -> Unit,
    onOpenLabFeatures: () -> Unit
) {
    val controlSnapshot by ControlPolicyStore.snapshot.collectAsState()
    val startupStatus = if (state.startOnBoot) {
        val modeLabel = if (state.bootLaunchMethod == LaunchMethod.ROOT && state.isRooted) {
            stringResource(R.string.settings_boot_method_root)
        } else {
            stringResource(R.string.settings_boot_method_wireless)
        }
        "${stringResource(R.string.tv_state_on)} • $modeLabel"
    } else {
        stringResource(R.string.tv_state_off)
    }
    val automationStatus = if (controlSnapshot.config.enabled) {
        stringResource(
            R.string.settings_automation_root_on,
            controlSnapshot.clients.count { it.enabled }
        )
    } else {
        stringResource(R.string.tv_state_off)
    }
    val securityStatus = when {
        state.adminStatus.isActive -> stringResource(adminRoleStatusRes(state.adminStatus.role))
        !state.serverRunning -> stringResource(R.string.settings_security_server_stopped_title)
        state.securityPolicy.accessPaused -> stringResource(R.string.settings_security_status_paused)
        else -> stringResource(R.string.settings_security_status_active)
    }
    val labStatus = if (NightDogClient.isEnabled()) {
        "NightDog • ${stringResource(R.string.tv_state_on)}"
    } else {
        "NightDog • ${stringResource(R.string.tv_state_off)}"
    }

    ShizukuLazyScaffold(
        title = stringResource(R.string.settings_title),
        onNavigateUp = onNavigateUp
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SettingsSection(stringResource(R.string.settings_group_service)) {
                    SettingsCategoryRow(
                        index = 0,
                        count = 3,
                        accentIndex = 0,
                        icon = SettingsCategory.STARTUP.icon,
                        title = stringResource(SettingsCategory.STARTUP.title),
                        subtitle = startupStatus,
                        onClick = { onSelectCategory(SettingsCategory.STARTUP) }
                    )
                    SettingsCategoryRow(
                        index = 1,
                        count = 3,
                        accentIndex = 1,
                        icon = SettingsCategory.AUTOMATION.icon,
                        title = stringResource(SettingsCategory.AUTOMATION.title),
                        subtitle = automationStatus,
                        onClick = { onSelectCategory(SettingsCategory.AUTOMATION) }
                    )
                    SettingsCategoryRow(
                        index = 2,
                        count = 3,
                        accentIndex = 2,
                        icon = R.drawable.ic_code_24dp,
                        title = stringResource(R.string.lab_features_title),
                        subtitle = labStatus,
                        onClick = onOpenLabFeatures
                    )
                }

                SettingsSection(stringResource(R.string.settings_group_security)) {
                    SettingsCategoryRow(
                        index = 0,
                        count = 1,
                        accentIndex = 1,
                        icon = SettingsCategory.SECURITY.icon,
                        title = stringResource(SettingsCategory.SECURITY.title),
                        subtitle = securityStatus,
                        onClick = { onSelectCategory(SettingsCategory.SECURITY) }
                    )
                }

                SettingsSection(stringResource(R.string.settings_group_personalization)) {
                    SettingsCategoryRow(
                        index = 0,
                        count = 2,
                        accentIndex = 0,
                        icon = SettingsCategory.APPEARANCE.icon,
                        title = stringResource(SettingsCategory.APPEARANCE.title),
                        subtitle = nightSummary,
                        onClick = { onSelectCategory(SettingsCategory.APPEARANCE) }
                    )
                    SettingsCategoryRow(
                        index = 1,
                        count = 2,
                        accentIndex = 2,
                        icon = SettingsCategory.LANGUAGE.icon,
                        title = stringResource(SettingsCategory.LANGUAGE.title),
                        subtitle = languageSummary,
                        onClick = { onSelectCategory(SettingsCategory.LANGUAGE) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PhoneSettingsCategoryScreen(
    category: SettingsCategory,
    state: SettingsUiState,
    nightSummary: String,
    languageSummary: String,
    contributors: String,
    onNavigateUp: () -> Unit,
    onOpenTranslationUrl: () -> Unit
) {
    ShizukuLazyScaffold(
        title = stringResource(category.title),
        onNavigateUp = onNavigateUp
    ) {
        when (category) {
            SettingsCategory.STARTUP -> item {
                StartupCategorySection(state)
            }

            SettingsCategory.SECURITY -> item {
                SecurityCategorySection(state)
            }

            SettingsCategory.AUTOMATION -> item {
                ControlSettingsContent()
            }

            SettingsCategory.APPEARANCE -> item {
                AppearanceCategorySection(state = state, nightSummary = nightSummary)
            }

            SettingsCategory.LANGUAGE -> item {
                LanguageCategorySection(
                    state = state,
                    languageSummary = languageSummary,
                    contributors = contributors,
                    onOpenTranslationUrl = onOpenTranslationUrl
                )
            }
        }
    }
}

@Composable
private fun StartupCategorySection(state: SettingsUiState) {
    val methodSummary = if (state.bootLaunchMethod == LaunchMethod.ROOT && state.isRooted) {
        stringResource(R.string.settings_boot_method_root)
    } else if (!state.isRooted) {
        stringResource(R.string.settings_boot_method_wireless_only_summary)
    } else {
        stringResource(R.string.settings_boot_method_wireless)
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val bootGroupCount = if (state.startOnBoot) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            SettingsSwitchItem(
                index = 0,
                count = bootGroupCount,
                icon = R.drawable.ic_server_restart,
                title = stringResource(R.string.settings_start_on_boot),
                summary = stringResource(R.string.settings_start_on_boot_summary),
                checked = state.startOnBoot,
                onCheckedChange = { state.updateStartOnBoot(it) }
            )

            if (state.startOnBoot) {
                SettingsItem(
                    index = 1,
                    count = bootGroupCount,
                    icon = if (state.bootLaunchMethod == LaunchMethod.ROOT && state.isRooted) {
                        R.drawable.ic_root_24dp
                    } else {
                        R.drawable.ic_wadb_24
                    },
                    title = stringResource(R.string.settings_boot_method_title),
                    summary = methodSummary,
                    onClick = { state.showBootMethodDialog = true }
                )
            }
        }

        if (state.startOnBoot && state.bootLaunchMethod != LaunchMethod.ROOT) {
            SettingsSection(stringResource(R.string.settings_startup_wireless_options)) {
                SettingsItem(
                    index = 0,
                    count = 3,
                    icon = R.drawable.ic_wadb_24,
                    title = stringResource(R.string.settings_boot_timeout_title),
                    summary = stringResource(R.string.settings_boot_timeout_summary, state.bootDiscoveryTimeoutSec),
                    onClick = { state.showBootTimeoutDialog = true }
                )
                SettingsItem(
                    index = 1,
                    count = 3,
                    icon = R.drawable.ic_server_restart,
                    title = stringResource(R.string.settings_boot_retries_title),
                    summary = stringResource(R.string.settings_boot_retries_summary, state.bootMaxRetries),
                    onClick = { state.showBootRetriesDialog = true }
                )
                SettingsSwitchItem(
                    index = 2,
                    count = 3,
                    icon = R.drawable.ic_outline_notifications_active_24,
                    title = stringResource(R.string.settings_boot_fallback_notification_title),
                    summary = stringResource(R.string.settings_boot_fallback_notification_summary),
                    checked = state.bootFallbackNotification,
                    onCheckedChange = { enabled ->
                        ShizukuSettings.setBootFallbackNotificationEnabled(enabled)
                        state.bootFallbackNotification = enabled
                    }
                )
            }
        }

        val legacyTcpRows = when {
            !EnvironmentUtils.supportsLegacyAdbTcp() -> 0
            state.adbTcpMode -> 2
            else -> 1
        }
        val offline by OfflineRestart.state.collectAsState()
        val adbOptionsCount = legacyTcpRows + 3
        SettingsSection(stringResource(R.string.settings_adb_options_section)) {
            if (legacyTcpRows > 0) {
                SettingsSwitchItem(
                    index = 0,
                    count = adbOptionsCount,
                    icon = R.drawable.ic_wadb_24,
                    title = stringResource(R.string.settings_adb_tcp_mode_title),
                    summary = stringResource(R.string.settings_adb_tcp_mode_summary, state.adbTcpPort),
                    checked = state.adbTcpMode,
                    onCheckedChange = { enabled ->
                        ShizukuSettings.setAdbTcpModeEnabled(enabled)
                        state.adbTcpMode = enabled
                    }
                )
            }
            if (legacyTcpRows == 2) {
                SettingsItem(
                    index = 1,
                    count = adbOptionsCount,
                    icon = R.drawable.ic_terminal_24,
                    title = stringResource(R.string.settings_adb_tcp_port_title),
                    summary = state.adbTcpPort.toString(),
                    onClick = { state.showAdbTcpPortDialog = true }
                )
            }
            SettingsSwitchItem(
                index = legacyTcpRows,
                count = adbOptionsCount,
                icon = R.drawable.ic_wadb_24,
                title = stringResource(R.string.settings_adb_disable_wifi_after_start_title),
                summary = stringResource(R.string.settings_adb_disable_wifi_after_start_summary),
                checked = state.disableWifiAdbAfterStart,
                onCheckedChange = { enabled ->
                    ShizukuSettings.setDisableWifiAdbAfterStartEnabled(enabled)
                    state.disableWifiAdbAfterStart = enabled
                }
            )
            SettingsSwitchItem(
                index = legacyTcpRows + 1,
                count = adbOptionsCount,
                icon = R.drawable.ic_adb_24dp,
                title = stringResource(R.string.settings_adb_disable_usb_on_stop_title),
                summary = stringResource(R.string.settings_adb_disable_usb_on_stop_summary),
                checked = state.disableUsbAdbOnStop,
                onCheckedChange = { enabled ->
                    ShizukuSettings.setDisableUsbAdbOnStopEnabled(enabled)
                    state.disableUsbAdbOnStop = enabled
                }
            )
            SettingsItem(
                index = legacyTcpRows + 2,
                count = adbOptionsCount,
                icon = R.drawable.ic_server_restart,
                title = stringResource(R.string.offline_title),
                summary = stringResource(offline.mode.label),
                onClick = { state.showOfflineDialog = true }
            )
        }
    }
}

@Composable
private fun SecurityCategorySection(state: SettingsUiState) {
    LaunchedEffect(Unit) { state.refreshSecurityState() }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (!state.serverRunning) {
            SettingsItem(
                index = 0,
                count = 1,
                icon = R.drawable.ic_warning_24,
                title = stringResource(R.string.settings_security_server_stopped_title),
                summary = stringResource(R.string.settings_security_server_stopped_summary),
                showChevron = false,
                onClick = { state.refreshSecurityState() }
            )
        } else {
            SettingsSection(stringResource(R.string.settings_security_section_protection)) {
                SettingsSwitchItem(
                    index = 0,
                    count = 2,
                    icon = R.drawable.ic_shield_24,
                    title = stringResource(R.string.settings_security_pause_access_title),
                    summary = stringResource(R.string.settings_security_pause_access_summary),
                    checked = state.securityPolicy.accessPaused,
                    onCheckedChange = { paused ->
                        state.updateSecurityPolicy { it.copy(accessPaused = paused) }
                    }
                )
                SettingsSwitchItem(
                    index = 1,
                    count = 2,
                    icon = R.drawable.ic_shield_24,
                    title = stringResource(R.string.settings_security_block_isolated_title),
                    summary = stringResource(R.string.settings_security_block_isolated_summary),
                    checked = state.securityPolicy.blockIsolatedProfiles,
                    onCheckedChange = { blocked ->
                        state.updateSecurityPolicy { it.copy(blockIsolatedProfiles = blocked) }
                    }
                )
            }

            val deliverySummary = if (
                state.securityPolicy.binderDeliveryMode == SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
            ) {
                stringResource(R.string.settings_security_delivery_authorized_only)
            } else {
                stringResource(R.string.settings_security_delivery_all_declared)
            }

            SettingsSection(stringResource(R.string.settings_security_section_delivery)) {
                SettingsItem(
                    index = 0,
                    count = 2,
                    icon = R.drawable.ic_settings_outline_24dp,
                    title = stringResource(R.string.settings_security_delivery_mode_title),
                    summary = deliverySummary,
                    onClick = { state.showDeliveryModeDialog = true }
                )
                SettingsSwitchItem(
                    index = 1,
                    count = 2,
                    icon = R.drawable.ic_baseline_link_24,
                    title = stringResource(R.string.settings_security_legacy_wire_title),
                    summary = stringResource(R.string.settings_security_legacy_wire_summary),
                    checked = state.securityPolicy.allowLegacyWire,
                    onCheckedChange = { allowed ->
                        state.updateSecurityPolicy { it.copy(allowLegacyWire = allowed) }
                    }
                )
            }

            SettingsSection(stringResource(R.string.settings_security_section_users)) {
                SettingsSwitchItem(
                    index = 0,
                    count = 2,
                    icon = R.drawable.ic_system_icon,
                    title = stringResource(R.string.settings_security_allow_work_profile_title),
                    summary = stringResource(R.string.settings_security_allow_work_profile_summary),
                    checked = state.securityPolicy.allowWorkProfile,
                    onCheckedChange = { allowed ->
                        state.updateSecurityPolicy { it.copy(allowWorkProfile = allowed) }
                    }
                )
                SettingsSwitchItem(
                    index = 1,
                    count = 2,
                    icon = R.drawable.ic_system_icon,
                    title = stringResource(R.string.settings_security_allow_secondary_users_title),
                    summary = stringResource(R.string.settings_security_allow_secondary_users_summary),
                    checked = state.securityPolicy.allowSecondaryUsers,
                    onCheckedChange = { allowed ->
                        state.updateSecurityPolicy { it.copy(allowSecondaryUsers = allowed) }
                    }
                )
            }

            if (state.deviceUsers.isNotEmpty()) {
                SettingsSection(stringResource(R.string.settings_security_section_detected_users)) {
                    state.deviceUsers.forEachIndexed { index, user ->
                        val kindLabel = when (user.kind) {
                            DeviceUserEntry.KIND_PRIMARY -> stringResource(R.string.settings_security_user_kind_primary)
                            DeviceUserEntry.KIND_WORK_PROFILE -> stringResource(R.string.settings_security_user_kind_work)
                            DeviceUserEntry.KIND_ISOLATED_CONTAINER -> stringResource(R.string.settings_security_user_kind_isolated)
                            else -> stringResource(R.string.settings_security_user_kind_secondary)
                        }
                        val userTitle = "${user.name} (ID ${user.userId})"
                        if (user.isPrimary) {
                            SettingsItem(
                                index = index,
                                count = state.deviceUsers.size,
                                icon = R.drawable.ic_shield_24,
                                title = userTitle,
                                summary = "$kindLabel • ${stringResource(R.string.settings_security_user_always_allowed)}",
                                showChevron = false,
                                onClick = null
                            )
                        } else if (user.isIsolated && state.securityPolicy.blockIsolatedProfiles) {
                            SettingsItem(
                                index = index,
                                count = state.deviceUsers.size,
                                icon = R.drawable.ic_warning_24,
                                title = userTitle,
                                summary = "$kindLabel • ${stringResource(R.string.settings_security_user_blocked_by_policy)}",
                                showChevron = false,
                                onClick = null
                            )
                        } else {
                            SettingsSwitchItem(
                                index = index,
                                count = state.deviceUsers.size,
                                icon = R.drawable.ic_system_icon,
                                title = userTitle,
                                summary = kindLabel,
                                checked = user.allowed,
                                onCheckedChange = { enabled ->
                                    state.updateSecurityPolicy { it.withUserAccess(user, enabled) }
                                }
                            )
                        }
                    }
                }
            }
        }

        if (state.adminStatus.isActive) {
            DeviceAdminSection(state)
        }
    }
}

@Composable
private fun DeviceAdminSection(state: SettingsUiState) {
    val canTransfer = state.adminStatus.isOwner && state.transferTargets.isNotEmpty()
    val itemCount = if (canTransfer) 2 else 1
    SettingsSection(stringResource(R.string.settings_security_section_device_admin)) {
        SettingsItem(
            index = 0,
            count = itemCount,
            icon = R.drawable.ic_warning_24,
            title = stringResource(adminRevokeTitleRes(state.adminStatus.role)),
            summary = stringResource(adminRevokeSummaryRes(state.adminStatus.role)),
            enabled = !state.adminActionInFlight,
            onClick = { state.showRevokeAdminDialog = true }
        )
        if (canTransfer) {
            SettingsItem(
                index = 1,
                count = itemCount,
                icon = R.drawable.ic_shield_24,
                title = stringResource(R.string.settings_device_admin_transfer_title),
                summary = stringResource(R.string.settings_device_admin_transfer_summary),
                enabled = !state.adminActionInFlight,
                onClick = { state.showTransferPickerDialog = true }
            )
        }
    }
}

@Composable
private fun AppearanceCategorySection(
    state: SettingsUiState,
    nightSummary: String
) {
    val showBlackNightTheme = state.nightMode != AppCompatDelegate.MODE_NIGHT_NO
    val showSystemColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val itemCount = 1 +
        (if (showBlackNightTheme) 1 else 0) +
        (if (showSystemColor) 1 else 0)
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        SettingsItem(
            index = 0,
            count = itemCount,
            icon = R.drawable.ic_outline_dark_mode_24,
            title = stringResource(R.string.dark_theme),
            summary = nightSummary,
            onClick = { state.showNightDialog = true }
        )
        if (showBlackNightTheme) {
            SettingsSwitchItem(
                index = 1,
                count = itemCount,
                icon = R.drawable.ic_outline_dark_mode_24,
                title = stringResource(R.string.settings_black_night_theme),
                summary = stringResource(R.string.settings_black_night_theme_summary),
                checked = state.blackNightTheme,
                onCheckedChange = { state.updateBlackNightTheme(it) }
            )
        }
        if (showSystemColor) {
            SettingsSwitchItem(
                index = if (showBlackNightTheme) 2 else 1,
                count = itemCount,
                icon = R.drawable.ic_settings_outline_24dp,
                title = stringResource(R.string.settings_use_system_color),
                checked = state.useSystemColor,
                onCheckedChange = { state.updateUseSystemColor(it) }
            )
        }
    }
}

@Composable
private fun LanguageCategorySection(
    state: SettingsUiState,
    languageSummary: String,
    contributors: String,
    onOpenTranslationUrl: () -> Unit
) {
    val showContributors = contributors.isNotBlank()
    val itemCount = 2 + (if (showContributors) 1 else 0)
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        SettingsItem(
            index = 0,
            count = itemCount,
            icon = R.drawable.ic_outline_translate_24,
            title = stringResource(R.string.settings_language),
            summary = languageSummary,
            onClick = { state.showLanguageDialog = true }
        )
        if (showContributors) {
            SettingsItem(
                index = 1,
                count = itemCount,
                icon = R.drawable.ic_outline_info_24,
                title = stringResource(R.string.settings_translation_contributors),
                summary = contributors,
                showChevron = false,
                onClick = null
            )
        }
        SettingsItem(
            index = if (showContributors) 2 else 1,
            count = itemCount,
            icon = R.drawable.ic_baseline_link_24,
            title = stringResource(R.string.settings_translation),
            summary = stringResource(R.string.settings_translation_summary),
            onClick = onOpenTranslationUrl
        )
    }
}

@Composable
internal fun SettingsDialogsHost(
    state: SettingsUiState,
    isWatch: Boolean,
    isTv: Boolean,
    localeOptions: List<LocaleOption>,
    nightValues: List<Int>,
    nightLabels: List<String>,
    onRecreate: () -> Unit,
    onOpenTranslationUrl: () -> Unit = {}
) {
    if (state.showTranslationDialog) {
        AlertDialog(
            onDismissRequest = { state.showTranslationDialog = false },
            title = { Text(stringResource(R.string.settings_translation)) },
            text = { Text(stringResource(R.string.settings_translation_dialog_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        state.showTranslationDialog = false
                        onOpenTranslationUrl()
                    }
                ) {
                    Text(stringResource(R.string.settings_translation_open_prs))
                }
            },
            dismissButton = {
                TextButton(onClick = { state.showTranslationDialog = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }

    if (state.showOfflineDialog) {
        val offline by OfflineRestart.state.collectAsState()
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.offline_title),
            choices = OfflineMode.entries.map { mode ->
                val summary = when (mode) {
                    OfflineMode.DISABLED -> null
                    OfflineMode.RESTART -> stringResource(R.string.offline_restart_hint)
                    OfflineMode.QUARTER_HOUR -> stringResource(R.string.offline_standby_hint)
                    else -> null
                }
                ChoiceOption(title = stringResource(mode.label), summary = summary)
            },
            selectedIndex = offline.mode.ordinal,
            onDismiss = { state.showOfflineDialog = false },
            onSelect = { index ->
                OfflineRestart.configure(OfflineMode.entries[index])
                state.showOfflineDialog = false
            }
        )
    }

    if (state.showLanguageDialog) {
        val choices = remember(localeOptions) {
            localeOptions.map {
                ChoiceOption(title = it.title, summary = it.summary, icon = R.drawable.ic_outline_translate_24)
            }
        }
        val selectedIndex = localeOptions.indexOfFirst { it.tag == state.languageTag }
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.settings_language),
            choices = choices,
            selectedIndex = selectedIndex,
            onDismiss = { state.showLanguageDialog = false },
            onSelect = { index ->
                state.applyLanguage(localeOptions[index].tag, onRecreate)
            }
        )
    }

    if (state.showNightDialog) {
        val choices = remember(nightValues, nightLabels) {
            nightValues.mapIndexed { index, _ ->
                ChoiceOption(
                    title = nightLabels[index],
                    icon = when (nightValues[index]) {
                        AppCompatDelegate.MODE_NIGHT_NO -> R.drawable.ic_outline_light_mode_24
                        AppCompatDelegate.MODE_NIGHT_YES -> R.drawable.ic_outline_dark_mode_24
                        else -> R.drawable.ic_settings_outline_24dp
                    }
                )
            }
        }
        val selectedIndex = nightValues.indexOf(state.nightMode)
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.dark_theme),
            choices = choices,
            selectedIndex = selectedIndex,
            onDismiss = { state.showNightDialog = false },
            onSelect = { index ->
                state.applyNightMode(nightValues[index], onRecreate)
            }
        )
    }

    if (state.showDeliveryModeDialog) {
        val deliveryChoices = listOf(
            ChoiceOption(
                title = stringResource(R.string.settings_security_delivery_all_declared),
                summary = stringResource(R.string.settings_security_delivery_all_declared_summary),
                icon = R.drawable.ic_settings_outline_24dp
            ),
            ChoiceOption(
                title = stringResource(R.string.settings_security_delivery_authorized_only),
                summary = stringResource(R.string.settings_security_delivery_authorized_only_summary),
                icon = R.drawable.ic_shield_24
            )
        )
        val selectedDelivery = if (
            state.securityPolicy.binderDeliveryMode == SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
        ) 1 else 0
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.settings_security_delivery_mode_title),
            choices = deliveryChoices,
            selectedIndex = selectedDelivery,
            onDismiss = { state.showDeliveryModeDialog = false },
            onSelect = { index ->
                val mode = if (index == 1) {
                    SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
                } else {
                    SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
                }
                state.updateSecurityPolicy { it.copy(binderDeliveryMode = mode) }
                state.showDeliveryModeDialog = false
            }
        )
    }

    if (state.showBootMethodDialog) {
        val bootMethodChoices = listOf(
            ChoiceOption(
                title = stringResource(R.string.settings_boot_method_wireless),
                summary = stringResource(R.string.settings_boot_method_wireless_desc),
                icon = R.drawable.ic_wadb_24,
                enabled = true
            ),
            ChoiceOption(
                title = stringResource(R.string.settings_boot_method_root),
                summary = if (state.isRooted) {
                    stringResource(R.string.settings_boot_method_root_desc)
                } else {
                    stringResource(R.string.settings_boot_method_root_unavailable)
                },
                icon = R.drawable.ic_root_24dp,
                enabled = state.isRooted
            )
        )
        val selectedMethodIndex = if (state.bootLaunchMethod == LaunchMethod.ROOT && state.isRooted) 1 else 0
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.settings_boot_method_title),
            choices = bootMethodChoices,
            selectedIndex = selectedMethodIndex,
            onDismiss = { state.showBootMethodDialog = false },
            onSelect = { index ->
                val chosen = if (index == 1 && state.isRooted) LaunchMethod.ROOT else LaunchMethod.ADB
                ShizukuSettings.setLastLaunchMode(chosen)
                state.bootLaunchMethod = chosen
                state.showBootMethodDialog = false
            }
        )
    }

    if (state.showBootTimeoutDialog) {
        val timeoutValues = listOf(15, 25, 45, 60)
        val timeoutChoices = timeoutValues.map { sec ->
            ChoiceOption(title = stringResource(R.string.settings_boot_timeout_summary, sec))
        }
        val selectedTimeout = timeoutValues.indexOf(state.bootDiscoveryTimeoutSec).coerceAtLeast(0)
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.settings_boot_timeout_title),
            choices = timeoutChoices,
            selectedIndex = selectedTimeout,
            onDismiss = { state.showBootTimeoutDialog = false },
            onSelect = { index ->
                val chosen = timeoutValues[index]
                ShizukuSettings.setBootDiscoveryTimeoutSeconds(chosen)
                state.bootDiscoveryTimeoutSec = chosen
                state.showBootTimeoutDialog = false
            }
        )
    }

    if (state.showBootRetriesDialog) {
        val retryValues = listOf(2, 4, 6)
        val retryChoices = retryValues.map { count ->
            ChoiceOption(title = stringResource(R.string.settings_boot_retries_summary, count))
        }
        val selectedRetries = retryValues.indexOf(state.bootMaxRetries).coerceAtLeast(0)
        PlatformChoiceDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(R.string.settings_boot_retries_title),
            choices = retryChoices,
            selectedIndex = selectedRetries,
            onDismiss = { state.showBootRetriesDialog = false },
            onSelect = { index ->
                val chosen = retryValues[index]
                ShizukuSettings.setBootMaxRetries(chosen)
                state.bootMaxRetries = chosen
                state.showBootRetriesDialog = false
            }
        )
    }

    if (state.showAdbTcpPortDialog && (isTv || isWatch)) {
        DevicePortDialog(state, isWatch)
    } else if (state.showAdbTcpPortDialog) {
        ShizukuExpressiveTheme {
            var portInput by remember(state.adbTcpPort) { mutableStateOf(state.adbTcpPort.toString()) }
            val parsedPort = portInput.trim().toIntOrNull()
            val validPort = parsedPort != null &&
                parsedPort in ShizukuSettings.MIN_ADB_TCP_PORT..ShizukuSettings.MAX_ADB_TCP_PORT
            AlertDialog(
                onDismissRequest = { state.showAdbTcpPortDialog = false },
                title = { Text(stringResource(R.string.settings_adb_tcp_port_title)) },
                text = {
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { value ->
                            portInput = value.filter { it.isDigit() }.take(5)
                        },
                        label = { Text(stringResource(R.string.settings_adb_tcp_port_hint)) },
                        singleLine = true,
                        isError = portInput.isNotEmpty() && !validPort
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = validPort,
                        onClick = {
                            val chosen = parsedPort ?: ShizukuSettings.DEFAULT_ADB_TCP_PORT
                            ShizukuSettings.setAdbTcpPort(chosen)
                            state.adbTcpPort = ShizukuSettings.getAdbTcpPort()
                            state.showAdbTcpPortDialog = false
                        }
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { state.showAdbTcpPortDialog = false }
                    ) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            )
        }
    }

    if (state.showRevokeAdminDialog) {
        PlatformConfirmDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(adminRevokeTitleRes(state.adminStatus.role)),
            message = stringResource(adminRevokeConfirmMessageRes(state.adminStatus.role)),
            confirmLabel = stringResource(R.string.settings_device_admin_revoke_action),
            confirmEnabled = !state.adminActionInFlight,
            onDismiss = {
                if (!state.adminActionInFlight) {
                    state.showRevokeAdminDialog = false
                }
            },
            onConfirm = { state.confirmRevokeDeviceAdmin() }
        )
    }

    if (state.showTransferPickerDialog) {
        val targets = state.transferTargets
        if (targets.isEmpty()) {
            state.showTransferPickerDialog = false
        } else {
            val targetChoices = targets.map { target ->
                ChoiceOption(
                    title = target.appLabel,
                    summary = target.componentName.flattenToShortString(),
                    icon = R.drawable.ic_shield_24
                )
            }
            PlatformChoiceDialog(
                isWatch = isWatch,
                isTv = isTv,
                title = stringResource(R.string.settings_device_admin_transfer_picker_title),
                choices = targetChoices,
                selectedIndex = -1,
                onDismiss = { state.showTransferPickerDialog = false },
                onSelect = { index ->
                    state.showTransferPickerDialog = false
                    targets.getOrNull(index)?.let { chosen ->
                        state.pendingTransferTarget = chosen
                    }
                }
            )
        }
    }

    val pendingTarget = state.pendingTransferTarget
    if (pendingTarget != null) {
        PlatformConfirmDialog(
            isWatch = isWatch,
            isTv = isTv,
            title = stringResource(
                R.string.settings_device_admin_transfer_confirm_title,
                pendingTarget.appLabel
            ),
            message = stringResource(
                R.string.settings_device_admin_transfer_confirm_message,
                pendingTarget.appLabel,
                pendingTarget.componentName.flattenToShortString()
            ),
            confirmLabel = stringResource(R.string.settings_device_admin_transfer_action),
            confirmEnabled = !state.adminActionInFlight,
            onDismiss = {
                if (!state.adminActionInFlight) {
                    state.pendingTransferTarget = null
                }
            },
            onConfirm = { state.confirmTransferOwnership(pendingTarget) }
        )
    }
}

@Composable
private fun PlatformChoiceDialog(
    isWatch: Boolean,
    isTv: Boolean,
    title: String,
    choices: List<ChoiceOption>,
    selectedIndex: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    if (isWatch) {
        WearShizukuTheme {
            WearChoiceDialog(
                title = title,
                choices = choices,
                selectedIndex = selectedIndex,
                onDismiss = onDismiss,
                onSelect = onSelect
            )
        }
    } else if (isTv) {
        TvShizukuTheme(wrapSurface = false) {
            TvChoiceDialog(
                title = title,
                choices = choices,
                selectedIndex = selectedIndex,
                onDismiss = onDismiss,
                onSelect = onSelect
            )
        }
    } else {
        ShizukuExpressiveTheme {
            ChoiceDialog(
                title = title,
                choices = choices,
                selectedIndex = selectedIndex,
                onDismiss = onDismiss,
                onSelect = onSelect
            )
        }
    }
}

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.settings

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.admin.DeviceOwnerBridge
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.control.ControlPolicyStore
import moe.shizuku.manager.ui.compose.AnimatedScreenContent
import moe.shizuku.manager.ui.compose.TvShizukuTheme
import moe.shizuku.manager.ui.compose.WearShizukuTheme
import moe.shizuku.manager.ui.compose.htmlToPlainText
import moe.shizuku.manager.utils.CustomTabsHelper
import moe.shizuku.manager.utils.EnvironmentUtils

class SettingsActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initialRoute: PhoneSettingsRoute = intent
            ?.getStringExtra(EXTRA_CATEGORY)
            ?.let { name -> SettingsCategory.entries.firstOrNull { it.name == name } }
            ?.let { PhoneSettingsRoute.Category(it) }
            ?: PhoneSettingsRoute.Root

        setContent {
            val state = rememberSettingsUiState(this)
            var phoneRoute by rememberSaveable(stateSaver = PhoneSettingsRouteSaver) {
                mutableStateOf(initialRoute)
            }
            var secondarySubscreen by rememberSaveable {
                mutableStateOf(SecondarySubscreen.ROOT)
            }

            val localeOptions = remember(state.languageTag) {
                buildLocaleOptions(this@SettingsActivity, state.languageTag)
            }
            val languageSummary = localeOptions.firstOrNull { it.tag == state.languageTag }?.title
                ?: stringResource(R.string.follow_system)
            val nightValues = resources.getIntArray(R.array.night_mode_value).toList()
            val nightLabels = stringArrayResource(R.array.night_mode).toList()
            val nightSummary = nightLabels.getOrElse(nightValues.indexOf(state.nightMode)) {
                stringResource(R.string.follow_system)
            }
            val contributors = htmlToPlainText(getString(R.string.translation_contributors))

            LaunchedEffect(state.recreateTick) {
                if (state.recreateTick > 0) {
                    delay(260)
                    recreate()
                }
            }

            val isWatch = EnvironmentUtils.isWatch(this@SettingsActivity)
            val isTv = EnvironmentUtils.isTV(this@SettingsActivity)
            val controlSnapshotGlobal by ControlPolicyStore.snapshot.collectAsState()

            Box(modifier = Modifier.fillMaxSize()) {
                if (isWatch) {
                    BackHandler(enabled = secondarySubscreen != SecondarySubscreen.ROOT) {
                        secondarySubscreen = SecondarySubscreen.ROOT
                    }
                    WearShizukuTheme {
                        AnimatedScreenContent(
                            targetState = secondarySubscreen,
                            label = "settingsWatchRoute",
                            depth = { it.depth }
                        ) { _ ->
                            WearSettingsScreen(
                                startOnBoot = state.startOnBoot,
                                onStartOnBootChange = { state.updateStartOnBoot(it) },
                                adbTcpMode = state.adbTcpMode,
                                onAdbTcpModeChange = { enabled ->
                                    ShizukuSettings.setAdbTcpModeEnabled(enabled)
                                    state.adbTcpMode = enabled
                                },
                                adbTcpPort = state.adbTcpPort,
                                disableWifiAdbAfterStart = state.disableWifiAdbAfterStart,
                                onDisableWifiAdbAfterStartChange = { enabled ->
                                    ShizukuSettings.setDisableWifiAdbAfterStartEnabled(enabled)
                                    state.disableWifiAdbAfterStart = enabled
                                },
                                disableUsbAdbOnStop = state.disableUsbAdbOnStop,
                                onDisableUsbAdbOnStopChange = { enabled ->
                                    ShizukuSettings.setDisableUsbAdbOnStopEnabled(enabled)
                                    state.disableUsbAdbOnStop = enabled
                                },
                                automationEnabled = controlSnapshotGlobal.config.enabled,
                                onAutomationEnabledChange = { enabled ->
                                    ControlPolicyStore.updateConfig(this@SettingsActivity) { it.copy(enabled = enabled) }
                                },
                                serverRunning = state.serverRunning,
                                accessPaused = state.securityPolicy.accessPaused,
                                onAccessPausedChange = { paused ->
                                    state.updateSecurityPolicy { it.copy(accessPaused = paused) }
                                },
                                adminStatus = state.adminStatus,
                                onRevokeAdminClick = { state.showRevokeAdminDialog = true },
                                onDeviceAdminReceiverOptInChange = { enabled ->
                                    state.updateDeviceAdminReceiverOptIn(enabled)
                                },
                                languageSummary = languageSummary,
                                onLanguageClick = { state.showLanguageDialog = true },
                                nightModeSummary = nightSummary,
                                onNightModeClick = { state.showNightDialog = true },
                                blackNightTheme = state.blackNightTheme,
                                onBlackNightThemeChange = { state.updateBlackNightTheme(it) },
                                useSystemColor = state.useSystemColor,
                                onUseSystemColorChange = { state.updateUseSystemColor(it) },
                                onLabFeaturesClick = {
                                    startActivity(Intent(this@SettingsActivity, LabFeaturesActivity::class.java))
                                }
                            )
                        }
                    }
                } else if (isTv) {
                    BackHandler(enabled = secondarySubscreen != SecondarySubscreen.ROOT) {
                        secondarySubscreen = SecondarySubscreen.ROOT
                    }
                    TvShizukuTheme {
                        AnimatedScreenContent(
                            targetState = secondarySubscreen,
                            label = "settingsTvRoute",
                            depth = { it.depth }
                        ) { subscreen ->
                            when (subscreen) {
                                SecondarySubscreen.LAB_FEATURES -> {
                                    TvLabMenuScreen(
                                        onNavigateUp = {
                                            secondarySubscreen = SecondarySubscreen.ROOT
                                        }
                                    )
                                }

                                else -> {
                                    TvSettingsScreen(
                                        onNavigateUp = { finish() },
                                        startOnBoot = state.startOnBoot,
                                        onStartOnBootChange = { state.updateStartOnBoot(it) },
                                        isRooted = state.isRooted,
                                        bootLaunchMethod = state.bootLaunchMethod,
                                        bootDiscoveryTimeoutSec = state.bootDiscoveryTimeoutSec,
                                        bootMaxRetries = state.bootMaxRetries,
                                        bootFallbackNotification = state.bootFallbackNotification,
                                        onBootMethodClick = { state.showBootMethodDialog = true },
                                        onBootTimeoutClick = { state.showBootTimeoutDialog = true },
                                        onBootRetriesClick = { state.showBootRetriesDialog = true },
                                        onBootFallbackNotificationChange = { enabled ->
                                            ShizukuSettings.setBootFallbackNotificationEnabled(enabled)
                                            state.bootFallbackNotification = enabled
                                        },
                                        adbTcpMode = state.adbTcpMode,
                                        onAdbTcpModeChange = { enabled ->
                                            ShizukuSettings.setAdbTcpModeEnabled(enabled)
                                            state.adbTcpMode = enabled
                                        },
                                        adbTcpPort = state.adbTcpPort,
                                        onAdbTcpPortClick = { state.showAdbTcpPortDialog = true },
                                        disableWifiAdbAfterStart = state.disableWifiAdbAfterStart,
                                        onDisableWifiAdbAfterStartChange = { enabled ->
                                            ShizukuSettings.setDisableWifiAdbAfterStartEnabled(enabled)
                                            state.disableWifiAdbAfterStart = enabled
                                        },
                                        disableUsbAdbOnStop = state.disableUsbAdbOnStop,
                                        onDisableUsbAdbOnStopChange = { enabled ->
                                            ShizukuSettings.setDisableUsbAdbOnStopEnabled(enabled)
                                            state.disableUsbAdbOnStop = enabled
                                        },
                                        automationEnabled = controlSnapshotGlobal.config.enabled,
                                        onAutomationEnabledChange = { enabled ->
                                            ControlPolicyStore.updateConfig(this@SettingsActivity) { it.copy(enabled = enabled) }
                                        },
                                        automationAllowIntents = controlSnapshotGlobal.config.allowBroadcastIntents,
                                        onAutomationAllowIntentsChange = { allow ->
                                            ControlPolicyStore.updateConfig(this@SettingsActivity) { it.copy(allowBroadcastIntents = allow) }
                                        },
                                        automationRequireHmac = controlSnapshotGlobal.config.requireHmacForIntents,
                                        onAutomationRequireHmacChange = { req ->
                                            ControlPolicyStore.updateConfig(this@SettingsActivity) { it.copy(requireHmacForIntents = req) }
                                        },
                                        onAutomationReloadClick = {
                                            val reloaded = ControlPolicyStore.reload(this@SettingsActivity)
                                            Toast.makeText(
                                                this@SettingsActivity,
                                                getString(R.string.settings_automation_reloaded_toast, reloaded.reloadGeneration),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        },
                                        serverRunning = state.serverRunning,
                                        securityPolicy = state.securityPolicy,
                                        onSecurityPauseChange = { paused ->
                                            state.updateSecurityPolicy { it.copy(accessPaused = paused) }
                                        },
                                        onSecurityBlockIsolatedChange = { blocked ->
                                            state.updateSecurityPolicy { it.copy(blockIsolatedProfiles = blocked) }
                                        },
                                        onSecurityLegacyWireChange = { allowed ->
                                            state.updateSecurityPolicy { it.copy(allowLegacyWire = allowed) }
                                        },
                                        onSecurityWorkProfileChange = { allowed ->
                                            state.updateSecurityPolicy { it.copy(allowWorkProfile = allowed) }
                                        },
                                        onSecuritySecondaryUsersChange = { allowed ->
                                            state.updateSecurityPolicy { it.copy(allowSecondaryUsers = allowed) }
                                        },
                                        adminStatus = state.adminStatus,
                                        canTransferOwnership = state.adminStatus.isOwner && state.transferTargets.isNotEmpty(),
                                        onRevokeAdminClick = { state.showRevokeAdminDialog = true },
                                        onTransferOwnershipClick = { state.showTransferPickerDialog = true },
                                        onDeviceAdminReceiverOptInChange = { enabled ->
                                            state.updateDeviceAdminReceiverOptIn(enabled)
                                        },
                                        languageSummary = languageSummary,
                                        onLanguageClick = { state.showLanguageDialog = true },
                                        nightSummary = nightSummary,
                                        onNightModeClick = { state.showNightDialog = true },
                                        blackNightTheme = state.blackNightTheme,
                                        onBlackNightThemeChange = { state.updateBlackNightTheme(it) },
                                        useSystemColor = state.useSystemColor,
                                        onUseSystemColorChange = { state.updateUseSystemColor(it) },
                                        onLabFeaturesClick = {
                                            secondarySubscreen = SecondarySubscreen.LAB_FEATURES
                                        },
                                        isDialogOpen = state.isAnyDialogOpen
                                    )
                                }
                            }
                        }
                    }
                } else {
                    PhoneSettingsContent(
                        state = state,
                        phoneRoute = phoneRoute,
                        onPhoneRouteChange = { phoneRoute = it },
                        nightSummary = nightSummary,
                        languageSummary = languageSummary,
                        contributors = contributors,
                        onNavigateUp = { finish() },
                        onOpenLabFeatures = {
                            startActivity(Intent(this@SettingsActivity, LabFeaturesActivity::class.java))
                        },
                        onOpenTranslationUrl = {
                            CustomTabsHelper.launchUrlOrCopy(
                                this@SettingsActivity,
                                getString(R.string.translation_url)
                            )
                        }
                    )
                }

                SettingsDialogsHost(
                    state = state,
                    isWatch = isWatch,
                    isTv = isTv,
                    localeOptions = localeOptions,
                    nightValues = nightValues,
                    nightLabels = nightLabels,
                    onRecreate = { recreate() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        DeviceOwnerBridge.refreshStatus(this)
    }

    companion object {
        const val EXTRA_CATEGORY = "extra_category"
    }
}

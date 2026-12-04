@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.settings

import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LANGUAGE
import moe.shizuku.manager.ShizukuSettings.NIGHT_MODE
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.app.ThemeHelper.KEY_BLACK_NIGHT_THEME
import moe.shizuku.manager.app.ThemeHelper.KEY_USE_SYSTEM_COLOR
import moe.shizuku.manager.ktx.isComponentEnabled
import moe.shizuku.manager.ktx.setComponentEnabled
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.adb.AdbSettings
import moe.shizuku.manager.receiver.AdbBootStartScheduler
import moe.shizuku.manager.receiver.BootCompleteReceiver
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.SettingsSection
import moe.shizuku.manager.ui.compose.SettingsSwitchItem
import moe.shizuku.manager.ui.compose.AnimatedScreenContent
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import moe.shizuku.manager.ui.compose.htmlToPlainText
import moe.shizuku.manager.utils.CustomTabsHelper
import rikka.core.util.ResourceUtils
import rikka.material.app.LocaleDelegate
import rikka.shizuku.Shizuku
import rikka.shizuku.manager.ShizukuLocales
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

import androidx.compose.runtime.collectAsState
import moe.shizuku.manager.control.ControlPolicyStore
import moe.shizuku.manager.control.ControlSettingsContent
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.ui.compose.SettingsMasterSwitchCard

private enum class SettingsCategory(
    @param:StringRes val title: Int,
    @param:StringRes val subtitle: Int,
    @param:DrawableRes val icon: Int
) {
    STARTUP(
        R.string.settings_startup,
        R.string.settings_category_startup_summary,
        R.drawable.ic_server_restart
    ),
    SECURITY(
        R.string.settings_security,
        R.string.settings_category_security_summary,
        R.drawable.ic_shield_24
    ),
    AUTOMATION(
        R.string.settings_automation,
        R.string.settings_category_automation_summary,
        R.drawable.ic_terminal_24
    ),
    APPEARANCE(
        R.string.settings_user_interface,
        R.string.settings_category_appearance_summary,
        R.drawable.ic_outline_dark_mode_24
    ),
    LANGUAGE(
        R.string.settings_language,
        R.string.settings_category_language_summary,
        R.drawable.ic_outline_translate_24
    )
}

private sealed interface PhoneSettingsRoute {
    val depth: Int

    data object Root : PhoneSettingsRoute {
        override val depth: Int = 0
    }

    data class Category(val category: SettingsCategory) : PhoneSettingsRoute {
        override val depth: Int = 1
    }
}

private enum class SecondarySubscreen(val depth: Int) {
    ROOT(0),
    LAB_FEATURES(1)
}

private val PhoneSettingsRouteSaver = Saver<PhoneSettingsRoute, String>(
    save = { route ->
        when (route) {
            PhoneSettingsRoute.Root -> "root"
            is PhoneSettingsRoute.Category -> "category:${route.category.name}"
        }
    },
    restore = { value ->
        when {
            value == "root" -> PhoneSettingsRoute.Root
            value.startsWith("category:") -> {
                val name = value.substringAfter("category:")
                SettingsCategory.entries.firstOrNull { it.name == name }
                    ?.let { PhoneSettingsRoute.Category(it) }
                    ?: PhoneSettingsRoute.Root
            }
            else -> PhoneSettingsRoute.Root
        }
    }
)

@Composable
private fun settingsCategoryAccent(index: Int): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when (index % 3) {
        0 -> scheme.primaryContainer to scheme.onPrimaryContainer
        1 -> scheme.secondaryContainer to scheme.onSecondaryContainer
        else -> scheme.tertiaryContainer to scheme.onTertiaryContainer
    }
}

@Composable
private fun SettingsCategoryRow(
    index: Int,
    count: Int,
    accentIndex: Int,
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val (container, onContainer) = settingsCategoryAccent(accentIndex)
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 14.dp),
        leadingContent = {
            ShizukuIcon(
                icon = icon,
                contentDescription = null,
                tint = onContainer,
                modifier = Modifier
                    .background(container, CircleShape)
                    .padding(10.dp)
            )
        },
        supportingContent = { Text(subtitle) }
    ) {
        Text(title)
    }
}

class SettingsActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val componentName = ComponentName(packageName, BootCompleteReceiver::class.java.name)

        setContent {
            val prefs = ShizukuSettings.getPreferences()
            val coroutineScope = rememberCoroutineScope()
            var startOnBoot by remember {
                mutableStateOf(
                    packageManager.isComponentEnabled(componentName) &&
                        ShizukuSettings.isStartOnBootEnabled()
                )
            }
            var languageTag by remember {
                mutableStateOf(prefs.getString(LANGUAGE, "SYSTEM") ?: "SYSTEM")
            }
            var nightMode by remember {
                mutableIntStateOf(ShizukuSettings.getNightMode())
            }
            var blackNightTheme by remember {
                mutableStateOf(ThemeHelper.isBlackNightTheme(this))
            }
            var useSystemColor by remember {
                mutableStateOf(ThemeHelper.isUsingSystemColor())
            }
            var showLanguageDialog by remember { mutableStateOf(false) }
            var showNightDialog by remember { mutableStateOf(false) }
            var showDeliveryModeDialog by remember { mutableStateOf(false) }
            val isRooted = remember { EnvironmentUtils.isRooted() }
            var bootLaunchMethod by remember {
                mutableIntStateOf(ShizukuSettings.resolveBootLaunchMethod(isRooted))
            }
            var bootDiscoveryTimeoutSec by remember {
                mutableIntStateOf(ShizukuSettings.getBootDiscoveryTimeoutSeconds())
            }
            var bootMaxRetries by remember {
                mutableIntStateOf(ShizukuSettings.getBootMaxRetries())
            }
            var bootFallbackNotification by remember {
                mutableStateOf(ShizukuSettings.isBootFallbackNotificationEnabled())
            }
            var showBootMethodDialog by remember { mutableStateOf(false) }
            var showBootTimeoutDialog by remember { mutableStateOf(false) }
            var showBootRetriesDialog by remember { mutableStateOf(false) }
            var adbTcpMode by remember {
                mutableStateOf(ShizukuSettings.isAdbTcpModeEnabled())
            }
            var adbTcpPort by remember {
                mutableIntStateOf(ShizukuSettings.getAdbTcpPort())
            }
            var disableWifiAdbAfterStart by remember {
                mutableStateOf(ShizukuSettings.isDisableWifiAdbAfterStartEnabled())
            }
            var disableUsbAdbOnStop by remember {
                mutableStateOf(ShizukuSettings.isDisableUsbAdbOnStopEnabled())
            }
            var showAdbTcpPortDialog by remember { mutableStateOf(false) }
            var serverRunning by remember { mutableStateOf(SecurityPolicyClient.isServerAvailable()) }
            var securityPolicy by remember {
                mutableStateOf(SecurityPolicyClient.getSecurityPolicy() ?: SecurityPolicyState())
            }
            var deviceUsers by remember {
                mutableStateOf(SecurityPolicyClient.getDeviceUsers())
            }

            fun refreshSecurityState() {
                val running = SecurityPolicyClient.isServerAvailable()
                serverRunning = running
                if (running) {
                    SecurityPolicyClient.getSecurityPolicy()?.let { securityPolicy = it }
                    deviceUsers = SecurityPolicyClient.getDeviceUsers()
                } else {
                    deviceUsers = emptyList()
                }
            }

            fun updateSecurityPolicy(transform: (SecurityPolicyState) -> SecurityPolicyState) {
                val updated = transform(securityPolicy)
                if (SecurityPolicyClient.setSecurityPolicy(updated)) {
                    securityPolicy = updated
                    deviceUsers = SecurityPolicyClient.getDeviceUsers()
                } else {
                    refreshSecurityState()
                }
            }

            DisposableEffect(Unit) {
                val receivedListener = Shizuku.OnBinderReceivedListener { refreshSecurityState() }
                val deadListener = Shizuku.OnBinderDeadListener { refreshSecurityState() }
                Shizuku.addBinderReceivedListenerSticky(receivedListener)
                Shizuku.addBinderDeadListener(deadListener)
                onDispose {
                    Shizuku.removeBinderReceivedListener(receivedListener)
                    Shizuku.removeBinderDeadListener(deadListener)
                }
            }
            var phoneRoute by rememberSaveable(stateSaver = PhoneSettingsRouteSaver) {
                mutableStateOf<PhoneSettingsRoute>(PhoneSettingsRoute.Root)
            }
            var secondarySubscreen by rememberSaveable {
                mutableStateOf(SecondarySubscreen.ROOT)
            }

            var recreateTick by remember { mutableIntStateOf(0) }

            val localeOptions = remember(languageTag) {
                buildLocaleOptions(languageTag)
            }
            val languageSummary = localeOptions.firstOrNull { it.tag == languageTag }?.title
                ?: stringResource(R.string.follow_system)
            val nightValues = resources.getIntArray(R.array.night_mode_value).toList()
            val nightLabels = stringArrayResource(R.array.night_mode).toList()
            val nightSummary = nightLabels.getOrElse(nightValues.indexOf(nightMode)) {
                stringResource(R.string.follow_system)
            }
            val contributors = htmlToPlainText(getString(R.string.translation_contributors))

            LaunchedEffect(recreateTick) {
                if (recreateTick > 0) {
                    delay(260)
                    recreate()
                }
            }

            val isWatch = moe.shizuku.manager.utils.EnvironmentUtils.isWatch(this@SettingsActivity)
            val isTv = moe.shizuku.manager.utils.EnvironmentUtils.isTV(this@SettingsActivity)

            fun updateStartOnBoot(enabled: Boolean) {
                packageManager.setComponentEnabled(componentName, enabled)
                ShizukuSettings.setStartOnBootEnabled(enabled)
                if (enabled) {
                    coroutineScope.launch(Dispatchers.IO) {
                        runCatching { AdbSettings.preProvisionForAutostart(this@SettingsActivity) }
                    }
                } else {
                    AdbBootStartScheduler.cancel(this@SettingsActivity)
                }
                startOnBoot = packageManager.isComponentEnabled(componentName) &&
                    ShizukuSettings.isStartOnBootEnabled()
            }

            val controlSnapshotGlobal by ControlPolicyStore.snapshot.collectAsState()
            androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {
                if (isWatch) {
                    BackHandler(enabled = secondarySubscreen != SecondarySubscreen.ROOT) {
                        secondarySubscreen = SecondarySubscreen.ROOT
                    }
                    moe.shizuku.manager.ui.compose.WearShizukuTheme {
                        AnimatedScreenContent(
                            targetState = secondarySubscreen,
                            label = "settingsWatchRoute",
                            depth = { it.depth }
                        ) { subscreen ->
                            when (subscreen) {
                                else -> {
                                    WearSettingsScreen(
                                        startOnBoot = startOnBoot,
                                        onStartOnBootChange = { updateStartOnBoot(it) },
                                        adbTcpMode = adbTcpMode,
                                        onAdbTcpModeChange = { enabled ->
                                            ShizukuSettings.setAdbTcpModeEnabled(enabled)
                                            adbTcpMode = enabled
                                        },
                                        adbTcpPort = adbTcpPort,
                                        disableWifiAdbAfterStart = disableWifiAdbAfterStart,
                                        onDisableWifiAdbAfterStartChange = { enabled ->
                                            ShizukuSettings.setDisableWifiAdbAfterStartEnabled(enabled)
                                            disableWifiAdbAfterStart = enabled
                                        },
                                        disableUsbAdbOnStop = disableUsbAdbOnStop,
                                        onDisableUsbAdbOnStopChange = { enabled ->
                                            ShizukuSettings.setDisableUsbAdbOnStopEnabled(enabled)
                                            disableUsbAdbOnStop = enabled
                                        },
                                        automationEnabled = controlSnapshotGlobal.config.enabled,
                                        onAutomationEnabledChange = { enabled ->
                                            ControlPolicyStore.updateConfig(this@SettingsActivity) { it.copy(enabled = enabled) }
                                        },
                                        serverRunning = serverRunning,
                                        accessPaused = securityPolicy.accessPaused,
                                        onAccessPausedChange = { paused ->
                                            updateSecurityPolicy { it.copy(accessPaused = paused) }
                                        },
                                        languageSummary = languageSummary,
                                        onLanguageClick = { showLanguageDialog = true },
                                        nightModeSummary = nightSummary,
                                        onNightModeClick = { showNightDialog = true },
                                        blackNightTheme = blackNightTheme,
                                        onBlackNightThemeChange = { enabled ->
                                            prefs.edit().putBoolean(KEY_BLACK_NIGHT_THEME, enabled).apply()
                                            blackNightTheme = enabled
                                            if (rikka.core.util.ResourceUtils.isNightMode(resources.configuration)) {
                                                recreateTick++
                                            }
                                        },
                                        useSystemColor = useSystemColor,
                                        onUseSystemColorChange = { enabled ->
                                            prefs.edit().putBoolean(KEY_USE_SYSTEM_COLOR, enabled).apply()
                                            useSystemColor = enabled
                                            recreateTick++
                                        },
                                        onLabFeaturesClick = {
                                            startActivity(android.content.Intent(this@SettingsActivity, LabFeaturesActivity::class.java))
                                        },
                                    )
                                }
                            }
                        }
                    }
                } else if (isTv) {
                    BackHandler(enabled = secondarySubscreen != SecondarySubscreen.ROOT) {
                        secondarySubscreen = SecondarySubscreen.ROOT
                    }
                    moe.shizuku.manager.ui.compose.TvShizukuTheme {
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
                                        startOnBoot = startOnBoot,
                                        onStartOnBootChange = { updateStartOnBoot(it) },
                                        isRooted = isRooted,
                                        bootLaunchMethod = bootLaunchMethod,
                                        bootDiscoveryTimeoutSec = bootDiscoveryTimeoutSec,
                                        bootMaxRetries = bootMaxRetries,
                                        bootFallbackNotification = bootFallbackNotification,
                                        onBootMethodClick = { showBootMethodDialog = true },
                                        onBootTimeoutClick = { showBootTimeoutDialog = true },
                                        onBootRetriesClick = { showBootRetriesDialog = true },
                                        onBootFallbackNotificationChange = { enabled ->
                                            ShizukuSettings.setBootFallbackNotificationEnabled(enabled)
                                            bootFallbackNotification = enabled
                                        },
                                        adbTcpMode = adbTcpMode,
                                        onAdbTcpModeChange = { enabled ->
                                            ShizukuSettings.setAdbTcpModeEnabled(enabled)
                                            adbTcpMode = enabled
                                        },
                                        adbTcpPort = adbTcpPort,
                                        onAdbTcpPortClick = { showAdbTcpPortDialog = true },
                                        disableWifiAdbAfterStart = disableWifiAdbAfterStart,
                                        onDisableWifiAdbAfterStartChange = { enabled ->
                                            ShizukuSettings.setDisableWifiAdbAfterStartEnabled(enabled)
                                            disableWifiAdbAfterStart = enabled
                                        },
                                        disableUsbAdbOnStop = disableUsbAdbOnStop,
                                        onDisableUsbAdbOnStopChange = { enabled ->
                                            ShizukuSettings.setDisableUsbAdbOnStopEnabled(enabled)
                                            disableUsbAdbOnStop = enabled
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
                                            android.widget.Toast.makeText(
                                                this@SettingsActivity,
                                                getString(R.string.settings_automation_reloaded_toast, reloaded.reloadGeneration),
                                                android.widget.Toast.LENGTH_SHORT
                                            ).show()
                                        },
                                        serverRunning = serverRunning,
                                        securityPolicy = securityPolicy,
                                        onSecurityPauseChange = { paused ->
                                            updateSecurityPolicy { it.copy(accessPaused = paused) }
                                        },
                                        onSecurityBlockIsolatedChange = { blocked ->
                                            updateSecurityPolicy { it.copy(blockIsolatedProfiles = blocked) }
                                        },
                                        onSecurityLegacyWireChange = { allowed ->
                                            updateSecurityPolicy { it.copy(allowLegacyWire = allowed) }
                                        },
                                        onSecurityWorkProfileChange = { allowed ->
                                            updateSecurityPolicy { it.copy(allowWorkProfile = allowed) }
                                        },
                                        onSecuritySecondaryUsersChange = { allowed ->
                                            updateSecurityPolicy { it.copy(allowSecondaryUsers = allowed) }
                                        },
                                        languageSummary = languageSummary,
                                        onLanguageClick = { showLanguageDialog = true },
                                        nightSummary = nightSummary,
                                        onNightModeClick = { showNightDialog = true },
                                        blackNightTheme = blackNightTheme,
                                        onBlackNightThemeChange = { enabled ->
                                            prefs.edit().putBoolean(KEY_BLACK_NIGHT_THEME, enabled).apply()
                                            blackNightTheme = enabled
                                            if (rikka.core.util.ResourceUtils.isNightMode(resources.configuration)) {
                                                recreateTick++
                                            }
                                        },
                                        useSystemColor = useSystemColor,
                                        onUseSystemColorChange = { enabled ->
                                            prefs.edit().putBoolean(KEY_USE_SYSTEM_COLOR, enabled).apply()
                                            useSystemColor = enabled
                                            recreateTick++
                                        },
                                        onLabFeaturesClick = {
                                            secondarySubscreen = SecondarySubscreen.LAB_FEATURES
                                        },
                                        isDialogOpen = showLanguageDialog ||
                                            showNightDialog ||
                                            showBootMethodDialog ||
                                            showBootTimeoutDialog ||
                                            showBootRetriesDialog ||
                                            showAdbTcpPortDialog ||
                                            showDeliveryModeDialog
                                    )
                                }
                            }
                        }
                    }
                } else {
                    ShizukuExpressiveTheme {
                        BackHandler(enabled = phoneRoute != PhoneSettingsRoute.Root) {
                            phoneRoute = PhoneSettingsRoute.Root
                        }

                        AnimatedScreenContent(
                            targetState = phoneRoute,
                            label = "settingsPhoneRoute",
                            depth = { it.depth }
                        ) { route ->
                            when (route) {
                                is PhoneSettingsRoute.Root -> {
                                    val controlSnapshot by ControlPolicyStore.snapshot.collectAsState()
                                    val startupStatus = if (startOnBoot) {
                                        val modeLabel = if (bootLaunchMethod == LaunchMethod.ROOT && isRooted) {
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
                                        !serverRunning -> stringResource(R.string.settings_security_server_stopped_title)
                                        securityPolicy.accessPaused -> stringResource(R.string.settings_security_status_paused)
                                        else -> stringResource(R.string.settings_security_status_active)
                                    }
                                    val labStatus = if (NightDogClient.isEnabled()) {
                                        "NightDog • ${stringResource(R.string.tv_state_on)}"
                                    } else {
                                        "NightDog • ${stringResource(R.string.tv_state_off)}"
                                    }

                                    ShizukuLazyScaffold(
                                        title = stringResource(R.string.settings_title),
                                        onNavigateUp = { finish() }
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
                                                        onClick = { phoneRoute = PhoneSettingsRoute.Category(SettingsCategory.STARTUP) }
                                                    )
                                                    SettingsCategoryRow(
                                                        index = 1,
                                                        count = 3,
                                                        accentIndex = 1,
                                                        icon = SettingsCategory.AUTOMATION.icon,
                                                        title = stringResource(SettingsCategory.AUTOMATION.title),
                                                        subtitle = automationStatus,
                                                        onClick = { phoneRoute = PhoneSettingsRoute.Category(SettingsCategory.AUTOMATION) }
                                                    )
                                                    SettingsCategoryRow(
                                                        index = 2,
                                                        count = 3,
                                                        accentIndex = 2,
                                                        icon = R.drawable.ic_code_24dp,
                                                        title = stringResource(R.string.lab_features_title),
                                                        subtitle = labStatus,
                                                        onClick = {
                                                            startActivity(android.content.Intent(this@SettingsActivity, LabFeaturesActivity::class.java))
                                                        }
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
                                                        onClick = { phoneRoute = PhoneSettingsRoute.Category(SettingsCategory.SECURITY) }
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
                                                        onClick = { phoneRoute = PhoneSettingsRoute.Category(SettingsCategory.APPEARANCE) }
                                                    )
                                                    SettingsCategoryRow(
                                                        index = 1,
                                                        count = 2,
                                                        accentIndex = 2,
                                                        icon = SettingsCategory.LANGUAGE.icon,
                                                        title = stringResource(SettingsCategory.LANGUAGE.title),
                                                        subtitle = languageSummary,
                                                        onClick = { phoneRoute = PhoneSettingsRoute.Category(SettingsCategory.LANGUAGE) }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                is PhoneSettingsRoute.Category -> {
                                    val activeCategory = route.category
                                    ShizukuLazyScaffold(
                                        title = stringResource(activeCategory.title),
                                        onNavigateUp = { phoneRoute = PhoneSettingsRoute.Root }
                                    ) {
                                        when (activeCategory) {
                                            SettingsCategory.STARTUP -> item {
                                                val methodSummary = if (bootLaunchMethod == LaunchMethod.ROOT && isRooted) {
                                                    stringResource(R.string.settings_boot_method_root)
                                                } else if (!isRooted) {
                                                    stringResource(R.string.settings_boot_method_wireless_only_summary)
                                                } else {
                                                    stringResource(R.string.settings_boot_method_wireless)
                                                }

                                                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                                    SettingsMasterSwitchCard(
                                                        title = stringResource(R.string.settings_start_on_boot),
                                                        summary = stringResource(R.string.settings_start_on_boot_summary),
                                                        icon = R.drawable.ic_server_restart,
                                                        checked = startOnBoot,
                                                        onCheckedChange = { updateStartOnBoot(it) }
                                                    )

                                                    if (startOnBoot) {
                                                        SettingsItem(
                                                            index = 0,
                                                            count = 1,
                                                            icon = if (bootLaunchMethod == LaunchMethod.ROOT && isRooted) {
                                                                R.drawable.ic_root_24dp
                                                            } else {
                                                                R.drawable.ic_wadb_24
                                                            },
                                                            title = stringResource(R.string.settings_boot_method_title),
                                                            summary = methodSummary,
                                                            onClick = { showBootMethodDialog = true }
                                                        )
                                                    }

                                                    if (startOnBoot && bootLaunchMethod != LaunchMethod.ROOT) {
                                                        SettingsSection(stringResource(R.string.settings_startup_wireless_options)) {
                                                            SettingsItem(
                                                                index = 0,
                                                                count = 3,
                                                                icon = R.drawable.ic_wadb_24,
                                                                title = stringResource(R.string.settings_boot_timeout_title),
                                                                summary = stringResource(R.string.settings_boot_timeout_summary, bootDiscoveryTimeoutSec),
                                                                onClick = { showBootTimeoutDialog = true }
                                                            )
                                                            SettingsItem(
                                                                index = 1,
                                                                count = 3,
                                                                icon = R.drawable.ic_server_restart,
                                                                title = stringResource(R.string.settings_boot_retries_title),
                                                                summary = stringResource(R.string.settings_boot_retries_summary, bootMaxRetries),
                                                                onClick = { showBootRetriesDialog = true }
                                                            )
                                                            SettingsSwitchItem(
                                                                index = 2,
                                                                count = 3,
                                                                icon = R.drawable.ic_outline_notifications_active_24,
                                                                title = stringResource(R.string.settings_boot_fallback_notification_title),
                                                                summary = stringResource(R.string.settings_boot_fallback_notification_summary),
                                                                checked = bootFallbackNotification,
                                                                onCheckedChange = { enabled ->
                                                                    ShizukuSettings.setBootFallbackNotificationEnabled(enabled)
                                                                    bootFallbackNotification = enabled
                                                                }
                                                            )
                                                        }
                                                    }

                                                    val legacyTcpRows = when {
                                                        !EnvironmentUtils.supportsLegacyAdbTcp() -> 0
                                                        adbTcpMode -> 2
                                                        else -> 1
                                                    }
                                                    val adbOptionsCount = legacyTcpRows + 2
                                                    SettingsSection(stringResource(R.string.settings_adb_options_section)) {
                                                        if (legacyTcpRows > 0) {
                                                            SettingsSwitchItem(
                                                                index = 0,
                                                                count = adbOptionsCount,
                                                                icon = R.drawable.ic_wadb_24,
                                                                title = stringResource(R.string.settings_adb_tcp_mode_title),
                                                                summary = stringResource(R.string.settings_adb_tcp_mode_summary, adbTcpPort),
                                                                checked = adbTcpMode,
                                                                onCheckedChange = { enabled ->
                                                                    ShizukuSettings.setAdbTcpModeEnabled(enabled)
                                                                    adbTcpMode = enabled
                                                                }
                                                            )
                                                        }
                                                        if (legacyTcpRows == 2) {
                                                            SettingsItem(
                                                                index = 1,
                                                                count = adbOptionsCount,
                                                                icon = R.drawable.ic_terminal_24,
                                                                title = stringResource(R.string.settings_adb_tcp_port_title),
                                                                summary = adbTcpPort.toString(),
                                                                onClick = { showAdbTcpPortDialog = true }
                                                            )
                                                        }
                                                        SettingsSwitchItem(
                                                            index = legacyTcpRows,
                                                            count = adbOptionsCount,
                                                            icon = R.drawable.ic_wadb_24,
                                                            title = stringResource(R.string.settings_adb_disable_wifi_after_start_title),
                                                            summary = stringResource(R.string.settings_adb_disable_wifi_after_start_summary),
                                                            checked = disableWifiAdbAfterStart,
                                                            onCheckedChange = { enabled ->
                                                                ShizukuSettings.setDisableWifiAdbAfterStartEnabled(enabled)
                                                                disableWifiAdbAfterStart = enabled
                                                            }
                                                        )
                                                        SettingsSwitchItem(
                                                            index = legacyTcpRows + 1,
                                                            count = adbOptionsCount,
                                                            icon = R.drawable.ic_adb_24dp,
                                                            title = stringResource(R.string.settings_adb_disable_usb_on_stop_title),
                                                            summary = stringResource(R.string.settings_adb_disable_usb_on_stop_summary),
                                                            checked = disableUsbAdbOnStop,
                                                            onCheckedChange = { enabled ->
                                                                ShizukuSettings.setDisableUsbAdbOnStopEnabled(enabled)
                                                                disableUsbAdbOnStop = enabled
                                                            }
                                                        )
                                                    }
                                                }
                                            }

                                            SettingsCategory.SECURITY -> item {
                                                LaunchedEffect(Unit) { refreshSecurityState() }
                                                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                                    if (!serverRunning) {
                                                        SettingsItem(
                                                            index = 0,
                                                            count = 1,
                                                            icon = R.drawable.ic_warning_24,
                                                            title = stringResource(R.string.settings_security_server_stopped_title),
                                                            summary = stringResource(R.string.settings_security_server_stopped_summary),
                                                            showChevron = false,
                                                            onClick = { refreshSecurityState() }
                                                        )
                                                    } else {
                                                        SettingsMasterSwitchCard(
                                                            title = stringResource(R.string.settings_security_pause_access_title),
                                                            summary = stringResource(R.string.settings_security_pause_access_summary),
                                                            icon = R.drawable.ic_shield_24,
                                                            checked = securityPolicy.accessPaused,
                                                            onCheckedChange = { paused ->
                                                                updateSecurityPolicy { it.copy(accessPaused = paused) }
                                                            }
                                                        )

                                                        SettingsSection(stringResource(R.string.settings_security_section_protection)) {
                                                            SettingsSwitchItem(
                                                                index = 0,
                                                                count = 1,
                                                                icon = R.drawable.ic_shield_24,
                                                                title = stringResource(R.string.settings_security_block_isolated_title),
                                                                summary = stringResource(R.string.settings_security_block_isolated_summary),
                                                                checked = securityPolicy.blockIsolatedProfiles,
                                                                onCheckedChange = { blocked ->
                                                                    updateSecurityPolicy { it.copy(blockIsolatedProfiles = blocked) }
                                                                }
                                                            )
                                                        }

                                                        val deliverySummary = if (
                                                            securityPolicy.binderDeliveryMode == SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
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
                                                                onClick = { showDeliveryModeDialog = true }
                                                            )
                                                            SettingsSwitchItem(
                                                                index = 1,
                                                                count = 2,
                                                                icon = R.drawable.ic_baseline_link_24,
                                                                title = stringResource(R.string.settings_security_legacy_wire_title),
                                                                summary = stringResource(R.string.settings_security_legacy_wire_summary),
                                                                checked = securityPolicy.allowLegacyWire,
                                                                onCheckedChange = { allowed ->
                                                                    updateSecurityPolicy { it.copy(allowLegacyWire = allowed) }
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
                                                                checked = securityPolicy.allowWorkProfile,
                                                                onCheckedChange = { allowed ->
                                                                    updateSecurityPolicy { it.copy(allowWorkProfile = allowed) }
                                                                }
                                                            )
                                                            SettingsSwitchItem(
                                                                index = 1,
                                                                count = 2,
                                                                icon = R.drawable.ic_system_icon,
                                                                title = stringResource(R.string.settings_security_allow_secondary_users_title),
                                                                summary = stringResource(R.string.settings_security_allow_secondary_users_summary),
                                                                checked = securityPolicy.allowSecondaryUsers,
                                                                onCheckedChange = { allowed ->
                                                                    updateSecurityPolicy { it.copy(allowSecondaryUsers = allowed) }
                                                                }
                                                            )
                                                        }

                                                        if (deviceUsers.isNotEmpty()) {
                                                            SettingsSection(stringResource(R.string.settings_security_section_detected_users)) {
                                                                deviceUsers.forEachIndexed { index, user ->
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
                                                                            count = deviceUsers.size,
                                                                            icon = R.drawable.ic_shield_24,
                                                                            title = userTitle,
                                                                            summary = "$kindLabel • ${stringResource(R.string.settings_security_user_always_allowed)}",
                                                                            showChevron = false,
                                                                            onClick = null
                                                                        )
                                                                    } else if (user.isIsolated && securityPolicy.blockIsolatedProfiles) {
                                                                        SettingsItem(
                                                                            index = index,
                                                                            count = deviceUsers.size,
                                                                            icon = R.drawable.ic_warning_24,
                                                                            title = userTitle,
                                                                            summary = "$kindLabel • ${stringResource(R.string.settings_security_user_blocked_by_policy)}",
                                                                            showChevron = false,
                                                                            onClick = null
                                                                        )
                                                                    } else {
                                                                        SettingsSwitchItem(
                                                                            index = index,
                                                                            count = deviceUsers.size,
                                                                            icon = R.drawable.ic_system_icon,
                                                                            title = userTitle,
                                                                            summary = kindLabel,
                                                                            checked = user.allowed,
                                                                            onCheckedChange = { enabled ->
                                                                                updateSecurityPolicy { cur ->
                                                                                    val nextUsers = cur.allowedUserIds.toMutableSet()
                                                                                    if (enabled) {
                                                                                        nextUsers.add(user.userId)
                                                                                    } else {
                                                                                        nextUsers.remove(user.userId)
                                                                                    }
                                                                                    cur.copy(
                                                                                        allowedUserIds = nextUsers,
                                                                                        allowWorkProfile = if (!enabled && user.isWorkProfile) false else cur.allowWorkProfile,
                                                                                        allowSecondaryUsers = if (!enabled && !user.isWorkProfile && !user.isIsolated) false else cur.allowSecondaryUsers
                                                                                    )
                                                                                }
                                                                            }
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }

                                            SettingsCategory.AUTOMATION -> item {
                                                ControlSettingsContent()
                                            }

                                            SettingsCategory.APPEARANCE -> {
                                                val showBlackNightTheme = nightMode != AppCompatDelegate.MODE_NIGHT_NO
                                                val showSystemColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                                val itemCount = 1 +
                                                    (if (showBlackNightTheme) 1 else 0) +
                                                    (if (showSystemColor) 1 else 0)
                                                item {
                                                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                                                        SettingsItem(
                                                            index = 0,
                                                            count = itemCount,
                                                            icon = R.drawable.ic_outline_dark_mode_24,
                                                            title = stringResource(R.string.dark_theme),
                                                            summary = nightSummary,
                                                            onClick = { showNightDialog = true }
                                                        )
                                                        if (showBlackNightTheme) {
                                                            SettingsSwitchItem(
                                                                index = 1,
                                                                count = itemCount,
                                                                icon = R.drawable.ic_outline_dark_mode_24,
                                                                title = stringResource(R.string.settings_black_night_theme),
                                                                summary = stringResource(R.string.settings_black_night_theme_summary),
                                                                checked = blackNightTheme,
                                                                onCheckedChange = { enabled ->
                                                                    prefs.edit().putBoolean(KEY_BLACK_NIGHT_THEME, enabled).apply()
                                                                    blackNightTheme = enabled
                                                                    if (ResourceUtils.isNightMode(resources.configuration)) {
                                                                        recreateTick++
                                                                    }
                                                                }
                                                            )
                                                        }
                                                        if (showSystemColor) {
                                                            SettingsSwitchItem(
                                                                index = if (showBlackNightTheme) 2 else 1,
                                                                count = itemCount,
                                                                icon = R.drawable.ic_settings_outline_24dp,
                                                                title = stringResource(R.string.settings_use_system_color),
                                                                checked = useSystemColor,
                                                                onCheckedChange = { enabled ->
                                                                    prefs.edit().putBoolean(KEY_USE_SYSTEM_COLOR, enabled).apply()
                                                                    useSystemColor = enabled
                                                                    recreateTick++
                                                                }
                                                            )
                                                        }
                                                    }
                                                }
                                            }

                                            SettingsCategory.LANGUAGE -> {
                                                val showContributors = contributors.isNotBlank()
                                                val itemCount = 2 + (if (showContributors) 1 else 0)
                                                item {
                                                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                                                        SettingsItem(
                                                            index = 0,
                                                            count = itemCount,
                                                            icon = R.drawable.ic_outline_translate_24,
                                                            title = stringResource(R.string.settings_language),
                                                            summary = languageSummary,
                                                            onClick = { showLanguageDialog = true }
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
                                                            summary = stringResource(
                                                                R.string.settings_translation_summary,
                                                                stringResource(R.string.app_name)
                                                            ),
                                                            onClick = {
                                                                CustomTabsHelper.launchUrlOrCopy(this@SettingsActivity, getString(R.string.translation_url))
                                                            }
                                                        )
                                                    }
                                                }
                                            }

                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (showLanguageDialog) {
                    val choices = remember {
                        localeOptions.map {
                            ChoiceOption(title = it.title, summary = it.summary, icon = R.drawable.ic_outline_translate_24)
                        }
                    }
                    val selectedIndex = localeOptions.indexOfFirst { it.tag == languageTag }
                    if (isWatch) {
                        moe.shizuku.manager.ui.compose.WearShizukuTheme {
                            WearChoiceDialog(
                                title = stringResource(R.string.settings_language),
                                choices = choices,
                                selectedIndex = selectedIndex,
                                onDismiss = { showLanguageDialog = false },
                                onSelect = { index ->
                                    val tag = localeOptions[index].tag
                                    prefs.edit().putString(LANGUAGE, tag).apply()
                                    languageTag = tag
                                    LocaleDelegate.defaultLocale = if (tag == "SYSTEM") LocaleDelegate.systemLocale else Locale.forLanguageTag(tag)
                                    showLanguageDialog = false
                                    recreate()
                                }
                            )
                        }
                    } else if (isTv) {
                        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
                            TvChoiceDialog(
                                title = stringResource(R.string.settings_language),
                                choices = choices,
                                selectedIndex = selectedIndex,
                                onDismiss = { showLanguageDialog = false },
                                onSelect = { index ->
                                    val tag = localeOptions[index].tag
                                    prefs.edit().putString(LANGUAGE, tag).apply()
                                    languageTag = tag
                                    LocaleDelegate.defaultLocale = if (tag == "SYSTEM") LocaleDelegate.systemLocale else Locale.forLanguageTag(tag)
                                    showLanguageDialog = false
                                    recreate()
                                }
                            )
                        }
                    } else {
                        ShizukuExpressiveTheme {
                            ChoiceDialog(
                                title = stringResource(R.string.settings_language),
                                choices = choices,
                                selectedIndex = selectedIndex,
                                onDismiss = { showLanguageDialog = false },
                                onSelect = { index ->
                                    val tag = localeOptions[index].tag
                                    prefs.edit().putString(LANGUAGE, tag).apply()
                                    languageTag = tag
                                    LocaleDelegate.defaultLocale = if (tag == "SYSTEM") LocaleDelegate.systemLocale else Locale.forLanguageTag(tag)
                                    showLanguageDialog = false
                                    recreate()
                                }
                            )
                        }
                    }
                }

                if (showNightDialog) {
                    val choices = remember {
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
                    val selectedIndex = nightValues.indexOf(nightMode)
                    if (isWatch) {
                        moe.shizuku.manager.ui.compose.WearShizukuTheme {
                            WearChoiceDialog(
                                title = stringResource(R.string.dark_theme),
                                choices = choices,
                                selectedIndex = selectedIndex,
                                onDismiss = { showNightDialog = false },
                                onSelect = { index ->
                                    val value = nightValues[index]
                                    prefs.edit().putInt(NIGHT_MODE, value).apply()
                                    nightMode = value
                                    AppCompatDelegate.setDefaultNightMode(value)
                                    showNightDialog = false
                                    recreate()
                                }
                            )
                        }
                    } else if (isTv) {
                        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
                            TvChoiceDialog(
                                title = stringResource(R.string.dark_theme),
                                choices = choices,
                                selectedIndex = selectedIndex,
                                onDismiss = { showNightDialog = false },
                                onSelect = { index ->
                                    val value = nightValues[index]
                                    prefs.edit().putInt(NIGHT_MODE, value).apply()
                                    nightMode = value
                                    AppCompatDelegate.setDefaultNightMode(value)
                                    showNightDialog = false
                                    recreate()
                                }
                            )
                        }
                    } else {
                        ShizukuExpressiveTheme {
                            ChoiceDialog(
                                title = stringResource(R.string.dark_theme),
                                choices = choices,
                                selectedIndex = selectedIndex,
                                onDismiss = { showNightDialog = false },
                                onSelect = { index ->
                                    val value = nightValues[index]
                                    prefs.edit().putInt(NIGHT_MODE, value).apply()
                                    nightMode = value
                                    AppCompatDelegate.setDefaultNightMode(value)
                                    showNightDialog = false
                                    recreate()
                                }
                            )
                        }
                    }
                }

                if (showDeliveryModeDialog) {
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
                        securityPolicy.binderDeliveryMode == SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
                    ) 1 else 0
                    if (isTv) {
                        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
                            TvChoiceDialog(
                                title = stringResource(R.string.settings_security_delivery_mode_title),
                                choices = deliveryChoices,
                                selectedIndex = selectedDelivery,
                                onDismiss = { showDeliveryModeDialog = false },
                                onSelect = { index ->
                                    val mode = if (index == 1) {
                                        SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
                                    } else {
                                        SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
                                    }
                                    updateSecurityPolicy { it.copy(binderDeliveryMode = mode) }
                                    showDeliveryModeDialog = false
                                }
                            )
                        }
                    } else {
                        ShizukuExpressiveTheme {
                            ChoiceDialog(
                                title = stringResource(R.string.settings_security_delivery_mode_title),
                                choices = deliveryChoices,
                                selectedIndex = selectedDelivery,
                                onDismiss = { showDeliveryModeDialog = false },
                                onSelect = { index ->
                                    val mode = if (index == 1) {
                                        SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY
                                    } else {
                                        SecurityPolicyState.BINDER_DELIVERY_ALL_DECLARED
                                    }
                                    updateSecurityPolicy { it.copy(binderDeliveryMode = mode) }
                                    showDeliveryModeDialog = false
                                }
                            )
                        }
                    }
                }

                if (showBootMethodDialog) {
                    val bootMethodChoices = listOf(
                        ChoiceOption(
                            title = stringResource(R.string.settings_boot_method_wireless),
                            summary = stringResource(R.string.settings_boot_method_wireless_desc),
                            icon = R.drawable.ic_wadb_24,
                            enabled = true
                        ),
                        ChoiceOption(
                            title = stringResource(R.string.settings_boot_method_root),
                            summary = if (isRooted) {
                                stringResource(R.string.settings_boot_method_root_desc)
                            } else {
                                stringResource(R.string.settings_boot_method_root_unavailable)
                            },
                            icon = R.drawable.ic_root_24dp,
                            enabled = isRooted
                        )
                    )
                    val selectedMethodIndex = if (bootLaunchMethod == LaunchMethod.ROOT && isRooted) 1 else 0
                    if (isTv) {
                        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
                            TvChoiceDialog(
                                title = stringResource(R.string.settings_boot_method_title),
                                choices = bootMethodChoices,
                                selectedIndex = selectedMethodIndex,
                                onDismiss = { showBootMethodDialog = false },
                                onSelect = { index ->
                                    val chosen = if (index == 1 && isRooted) LaunchMethod.ROOT else LaunchMethod.ADB
                                    ShizukuSettings.setLastLaunchMode(chosen)
                                    bootLaunchMethod = chosen
                                    showBootMethodDialog = false
                                }
                            )
                        }
                    } else {
                        ShizukuExpressiveTheme {
                            ChoiceDialog(
                                title = stringResource(R.string.settings_boot_method_title),
                                choices = bootMethodChoices,
                                selectedIndex = selectedMethodIndex,
                                onDismiss = { showBootMethodDialog = false },
                                onSelect = { index ->
                                    val chosen = if (index == 1 && isRooted) LaunchMethod.ROOT else LaunchMethod.ADB
                                    ShizukuSettings.setLastLaunchMode(chosen)
                                    bootLaunchMethod = chosen
                                    showBootMethodDialog = false
                                }
                            )
                        }
                    }
                }

                if (showBootTimeoutDialog) {
                    val timeoutValues = listOf(15, 25, 45, 60)
                    val timeoutChoices = timeoutValues.map { sec ->
                        ChoiceOption(title = stringResource(R.string.settings_boot_timeout_summary, sec))
                    }
                    val selectedTimeout = timeoutValues.indexOf(bootDiscoveryTimeoutSec).coerceAtLeast(0)
                    if (isTv) {
                        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
                            TvChoiceDialog(
                                title = stringResource(R.string.settings_boot_timeout_title),
                                choices = timeoutChoices,
                                selectedIndex = selectedTimeout,
                                onDismiss = { showBootTimeoutDialog = false },
                                onSelect = { index ->
                                    val chosen = timeoutValues[index]
                                    ShizukuSettings.setBootDiscoveryTimeoutSeconds(chosen)
                                    bootDiscoveryTimeoutSec = chosen
                                    showBootTimeoutDialog = false
                                }
                            )
                        }
                    } else {
                        ShizukuExpressiveTheme {
                            ChoiceDialog(
                                title = stringResource(R.string.settings_boot_timeout_title),
                                choices = timeoutChoices,
                                selectedIndex = selectedTimeout,
                                onDismiss = { showBootTimeoutDialog = false },
                                onSelect = { index ->
                                    val chosen = timeoutValues[index]
                                    ShizukuSettings.setBootDiscoveryTimeoutSeconds(chosen)
                                    bootDiscoveryTimeoutSec = chosen
                                    showBootTimeoutDialog = false
                                }
                            )
                        }
                    }
                }

                if (showBootRetriesDialog) {
                    val retryValues = listOf(2, 4, 6)
                    val retryChoices = retryValues.map { count ->
                        ChoiceOption(title = stringResource(R.string.settings_boot_retries_summary, count))
                    }
                    val selectedRetries = retryValues.indexOf(bootMaxRetries).coerceAtLeast(0)
                    if (isTv) {
                        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
                            TvChoiceDialog(
                                title = stringResource(R.string.settings_boot_retries_title),
                                choices = retryChoices,
                                selectedIndex = selectedRetries,
                                onDismiss = { showBootRetriesDialog = false },
                                onSelect = { index ->
                                    val chosen = retryValues[index]
                                    ShizukuSettings.setBootMaxRetries(chosen)
                                    bootMaxRetries = chosen
                                    showBootRetriesDialog = false
                                }
                            )
                        }
                    } else {
                        ShizukuExpressiveTheme {
                            ChoiceDialog(
                                title = stringResource(R.string.settings_boot_retries_title),
                                choices = retryChoices,
                                selectedIndex = selectedRetries,
                                onDismiss = { showBootRetriesDialog = false },
                                onSelect = { index ->
                                    val chosen = retryValues[index]
                                    ShizukuSettings.setBootMaxRetries(chosen)
                                    bootMaxRetries = chosen
                                    showBootRetriesDialog = false
                                }
                            )
                        }
                    }
                }

                if (showAdbTcpPortDialog) {
                    ShizukuExpressiveTheme {
                        var portInput by remember(adbTcpPort) { mutableStateOf(adbTcpPort.toString()) }
                        val parsedPort = portInput.trim().toIntOrNull()
                        val validPort = parsedPort != null &&
                            parsedPort in ShizukuSettings.MIN_ADB_TCP_PORT..ShizukuSettings.MAX_ADB_TCP_PORT
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { showAdbTcpPortDialog = false },
                            title = { Text(stringResource(R.string.settings_adb_tcp_port_title)) },
                            text = {
                                androidx.compose.material3.OutlinedTextField(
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
                                androidx.compose.material3.TextButton(
                                    enabled = validPort,
                                    onClick = {
                                        val chosen = parsedPort ?: ShizukuSettings.DEFAULT_ADB_TCP_PORT
                                        ShizukuSettings.setAdbTcpPort(chosen)
                                        adbTcpPort = ShizukuSettings.getAdbTcpPort()
                                        showAdbTcpPortDialog = false
                                    }
                                ) {
                                    Text(stringResource(android.R.string.ok))
                                }
                            },
                            dismissButton = {
                                androidx.compose.material3.TextButton(
                                    onClick = { showAdbTcpPortDialog = false }
                                ) {
                                    Text(stringResource(android.R.string.cancel))
                                }
                            }
                        )
                    }
                }

            }
        }
    }

    private fun buildLocaleOptions(currentTag: String): List<LocaleOption> {
        val localeTags = ShizukuLocales.LOCALES
        val displayLocaleTags = ShizukuLocales.DISPLAY_LOCALES
        val currentLocale = ShizukuSettings.getLocale()

        return localeTags.mapIndexed { index, tag ->
            if (index == 0) {
                LocaleOption(tag.toString(), getString(R.string.follow_system), null)
            } else {
                val locale = Locale.forLanguageTag(displayLocaleTags[index].toString())
                val localeName = if (!TextUtils.isEmpty(locale.script)) locale.getDisplayScript(locale) else locale.getDisplayName(locale)
                val localizedLocaleName = if (!TextUtils.isEmpty(locale.script)) locale.getDisplayScript(currentLocale) else locale.getDisplayName(currentLocale)
                LocaleOption(
                    tag = tag.toString(),
                    title = if (tag.toString() == currentTag) localizedLocaleName else localeName,
                    summary = if (tag.toString() == currentTag || localeName == localizedLocaleName) null else localizedLocaleName
                )
            }
        }
    }

    private data class LocaleOption(val tag: String, val title: String, val summary: String?)
}

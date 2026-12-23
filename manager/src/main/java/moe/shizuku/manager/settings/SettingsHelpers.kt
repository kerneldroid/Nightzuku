@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.settings

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LANGUAGE
import moe.shizuku.manager.ShizukuSettings.NIGHT_MODE
import moe.shizuku.manager.adb.AdbSettings
import moe.shizuku.manager.admin.DeviceAdminRecovery
import moe.shizuku.manager.app.ThemeHelper
import moe.shizuku.manager.app.ThemeHelper.KEY_BLACK_NIGHT_THEME
import moe.shizuku.manager.app.ThemeHelper.KEY_USE_SYSTEM_COLOR
import moe.shizuku.manager.ktx.isComponentEnabled
import moe.shizuku.manager.ktx.setComponentEnabled
import moe.shizuku.manager.receiver.AdbBootStartScheduler
import moe.shizuku.manager.receiver.BootCompleteReceiver
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.core.util.ResourceUtils
import rikka.material.app.LocaleDelegate
import rikka.shizuku.Shizuku
import rikka.shizuku.manager.ShizukuLocales
import java.util.Locale

internal enum class SettingsCategory(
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

internal sealed interface PhoneSettingsRoute {
    val depth: Int

    data object Root : PhoneSettingsRoute {
        override val depth: Int = 0
    }

    data class Category(val category: SettingsCategory) : PhoneSettingsRoute {
        override val depth: Int = 1
    }
}

// Save by name instead of letting rememberSaveable store the enum as Serializable:
// Java deserialization of an enum reflectively calls values(), which R8 may strip
// in release builds, crashing state restoration after process death.
internal val PhoneSettingsRouteSaver = androidx.compose.runtime.saveable.Saver<PhoneSettingsRoute, String>(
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

internal data class LocaleOption(val tag: String, val title: String, val summary: String?)

internal fun buildLocaleOptions(context: Context, currentTag: String): List<LocaleOption> {
    val currentLocale = ShizukuSettings.getLocale()
    val followSystem = LocaleOption(ShizukuLocales.SYSTEM, context.getString(R.string.follow_system), null)

    return listOf(followSystem) + ShizukuLocales.languages.map { tag ->
        // Include the region so Traditional Chinese for Hong Kong and Taiwan stay distinct.
        val locale = Locale.forLanguageTag(tag)
        val nativeName = locale.getDisplayName(locale)
        val localizedName = locale.getDisplayName(currentLocale)
        LocaleOption(
            tag = tag,
            title = if (tag == currentTag) localizedName else nativeName,
            summary = localizedName.takeUnless { tag == currentTag || it == nativeName }
        )
    }
}

@Stable
internal class SettingsUiState(
    private val context: Context,
    private val componentName: ComponentName,
    private val prefs: SharedPreferences,
    private val coroutineScope: CoroutineScope,
    val isRooted: Boolean
) {
    var startOnBoot by mutableStateOf(
        context.packageManager.isComponentEnabled(componentName) &&
            ShizukuSettings.isStartOnBootEnabled()
    )
    var languageTag by mutableStateOf(ShizukuSettings.getLanguageTag())
    var nightMode by mutableIntStateOf(ShizukuSettings.getNightMode())
    var blackNightTheme by mutableStateOf(ThemeHelper.isBlackNightTheme(context))
    var useSystemColor by mutableStateOf(ThemeHelper.isUsingSystemColor())

    var showLanguageDialog by mutableStateOf(false)
    var showTranslationDialog by mutableStateOf(false)
    var showNightDialog by mutableStateOf(false)
    var showDeliveryModeDialog by mutableStateOf(false)

    var bootLaunchMethod by mutableIntStateOf(ShizukuSettings.resolveBootLaunchMethod(isRooted))
    var bootDiscoveryTimeoutSec by mutableIntStateOf(ShizukuSettings.getBootDiscoveryTimeoutSeconds())
    var bootMaxRetries by mutableIntStateOf(ShizukuSettings.getBootMaxRetries())
    var bootFallbackNotification by mutableStateOf(ShizukuSettings.isBootFallbackNotificationEnabled())

    var showOfflineDialog by mutableStateOf(false)
    var showBootMethodDialog by mutableStateOf(false)
    var showBootTimeoutDialog by mutableStateOf(false)
    var showBootRetriesDialog by mutableStateOf(false)

    var adbTcpMode by mutableStateOf(ShizukuSettings.isAdbTcpModeEnabled())
    var adbTcpPort by mutableIntStateOf(ShizukuSettings.getAdbTcpPort())
    var disableWifiAdbAfterStart by mutableStateOf(ShizukuSettings.isDisableWifiAdbAfterStartEnabled())
    var disableUsbAdbOnStop by mutableStateOf(ShizukuSettings.isDisableUsbAdbOnStopEnabled())
    var showAdbTcpPortDialog by mutableStateOf(false)

    var serverRunning by mutableStateOf(false)
    var securityPolicy by mutableStateOf(SecurityPolicyState())
    var deviceUsers by mutableStateOf<List<DeviceUserEntry>>(emptyList())

    var adminStatus by mutableStateOf(DeviceAdminRecovery.refreshStatus(context))
    var transferTargets by mutableStateOf<List<DeviceAdminRecovery.TransferTarget>>(emptyList())
    var showRevokeAdminDialog by mutableStateOf(false)
    var showTransferPickerDialog by mutableStateOf(false)
    var pendingTransferTarget by mutableStateOf<DeviceAdminRecovery.TransferTarget?>(null)
    var adminActionInFlight by mutableStateOf(false)

    var recreateTick by mutableIntStateOf(0)

    val isAnyDialogOpen: Boolean
        get() = showOfflineDialog ||
            showLanguageDialog ||
            showNightDialog ||
            showBootMethodDialog ||
            showBootTimeoutDialog ||
            showBootRetriesDialog ||
            showAdbTcpPortDialog ||
            showDeliveryModeDialog ||
            showRevokeAdminDialog ||
            showTransferPickerDialog ||
            pendingTransferTarget != null

    fun refreshAdminState() {
        val updated = DeviceAdminRecovery.refreshStatus(context)
        adminStatus = updated
        if (updated.isOwner) {
            coroutineScope.launch {
                transferTargets = withContext(Dispatchers.IO) {
                    DeviceAdminRecovery.getEligibleTransferTargets(context)
                }
            }
        } else {
            transferTargets = emptyList()
        }
    }

    fun confirmRevokeDeviceAdmin() {
        if (adminActionInFlight) return
        adminActionInFlight = true
        coroutineScope.launch {
            try {
                val result = DeviceAdminRecovery.revokeOwnershipOrAdminAndSettle(context)
                showRevokeAdminDialog = false
                refreshAdminState()
                val feedback = when (result) {
                    is DeviceAdminRecovery.RevokeResult.Success -> when (result.previousRole) {
                        DeviceAdminRecovery.AdminRole.DEVICE_OWNER ->
                            context.getString(R.string.settings_device_admin_revoked_device_owner)
                        DeviceAdminRecovery.AdminRole.PROFILE_OWNER ->
                            context.getString(R.string.settings_device_admin_revoked_profile_owner)
                        else ->
                            context.getString(R.string.settings_device_admin_revoked_admin)
                    }
                    is DeviceAdminRecovery.RevokeResult.ManagedProfileUnsupported ->
                        context.getString(R.string.settings_device_admin_revoke_managed_profile_error)
                    is DeviceAdminRecovery.RevokeResult.Failed ->
                        context.getString(R.string.settings_device_admin_revoke_failed, result.reason)
                    DeviceAdminRecovery.RevokeResult.NotActive ->
                        context.getString(R.string.settings_device_admin_revoked_admin)
                }
                Toast.makeText(context, feedback, Toast.LENGTH_LONG).show()
            } finally {
                adminActionInFlight = false
            }
        }
    }

    fun confirmTransferOwnership(target: DeviceAdminRecovery.TransferTarget) {
        if (adminActionInFlight) return
        adminActionInFlight = true
        coroutineScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    DeviceAdminRecovery.transferOwnership(context, target.componentName)
                }
                pendingTransferTarget = null
                refreshAdminState()
                val feedback = when (result) {
                    is DeviceAdminRecovery.TransferResult.Success ->
                        context.getString(R.string.settings_device_admin_transfer_success, target.appLabel)
                    is DeviceAdminRecovery.TransferResult.Failed ->
                        context.getString(R.string.settings_device_admin_transfer_failed, result.reason)
                    DeviceAdminRecovery.TransferResult.UnsupportedApi ->
                        context.getString(R.string.settings_device_admin_transfer_failed, "Android 9+ required")
                    DeviceAdminRecovery.TransferResult.NotOwner ->
                        context.getString(R.string.settings_device_admin_transfer_failed, "Not active owner")
                }
                Toast.makeText(context, feedback, Toast.LENGTH_LONG).show()
            } finally {
                adminActionInFlight = false
            }
        }
    }

    private var securityRefreshGeneration = 0L

    fun refreshSecurityState() {
        val gen = ++securityRefreshGeneration
        coroutineScope.launch {
            val (running, policy, users) = withContext(Dispatchers.IO) {
                val available = SecurityPolicyClient.isServerAvailable()
                if (available) {
                    Triple(
                        true,
                        SecurityPolicyClient.getSecurityPolicy(),
                        SecurityPolicyClient.getDeviceUsers()
                    )
                } else {
                    Triple(false, null, emptyList())
                }
            }
            if (gen != securityRefreshGeneration) return@launch
            serverRunning = running
            if (running) {
                policy?.let { securityPolicy = it }
                deviceUsers = users
            } else {
                deviceUsers = emptyList()
            }
            refreshAdminState()
        }
    }

    fun updateSecurityPolicy(transform: (SecurityPolicyState) -> SecurityPolicyState) {
        val updated = transform(securityPolicy)
        val gen = ++securityRefreshGeneration
        coroutineScope.launch {
            val (applied, users) = withContext(Dispatchers.IO) {
                if (SecurityPolicyClient.setSecurityPolicy(updated)) {
                    true to SecurityPolicyClient.getDeviceUsers()
                } else {
                    false to emptyList()
                }
            }
            if (gen != securityRefreshGeneration) return@launch
            if (applied) {
                securityPolicy = updated
                deviceUsers = users
            } else {
                refreshSecurityState()
            }
        }
    }

    fun updateStartOnBoot(enabled: Boolean) {
        context.packageManager.setComponentEnabled(componentName, enabled)
        ShizukuSettings.setStartOnBootEnabled(enabled)
        if (enabled) {
            coroutineScope.launch(Dispatchers.IO) {
                runCatching { AdbSettings.preProvisionForAutostart(context) }
            }
        } else {
            AdbBootStartScheduler.cancel(context)
        }
        startOnBoot = context.packageManager.isComponentEnabled(componentName) &&
            ShizukuSettings.isStartOnBootEnabled()
    }

    fun updateBlackNightTheme(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BLACK_NIGHT_THEME, enabled).apply()
        blackNightTheme = enabled
        if (ResourceUtils.isNightMode(context.resources.configuration)) {
            recreateTick++
        }
    }

    fun updateUseSystemColor(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_SYSTEM_COLOR, enabled).apply()
        useSystemColor = enabled
        recreateTick++
    }

    fun applyLanguage(tag: String, onRecreate: () -> Unit) {
        val selection = ShizukuLocales.selection(tag)
        prefs.edit().putString(LANGUAGE, selection).apply()
        languageTag = selection
        LocaleDelegate.defaultLocale = if (selection == ShizukuLocales.SYSTEM) {
            LocaleDelegate.systemLocale
        } else {
            Locale.forLanguageTag(selection)
        }
        showLanguageDialog = false
        onRecreate()
    }

    fun applyNightMode(value: Int, onRecreate: () -> Unit) {
        prefs.edit().putInt(NIGHT_MODE, value).apply()
        nightMode = value
        AppCompatDelegate.setDefaultNightMode(value)
        showNightDialog = false
        onRecreate()
    }
}

@Composable
internal fun rememberSettingsUiState(context: Context): SettingsUiState {
    val coroutineScope = rememberCoroutineScope()
    val componentName = remember(context.packageName) {
        ComponentName(context.packageName, BootCompleteReceiver::class.java.name)
    }
    val prefs = remember { ShizukuSettings.getPreferences() }
    val isRooted = remember { EnvironmentUtils.isRooted() }
    val state = remember(context, componentName, prefs, isRooted) {
        SettingsUiState(
            context = context,
            componentName = componentName,
            prefs = prefs,
            coroutineScope = coroutineScope,
            isRooted = isRooted
        )
    }

    DisposableEffect(state) {
        val receivedListener = Shizuku.OnBinderReceivedListener { state.refreshSecurityState() }
        val deadListener = Shizuku.OnBinderDeadListener { state.refreshSecurityState() }
        Shizuku.addBinderReceivedListenerSticky(receivedListener)
        Shizuku.addBinderDeadListener(deadListener)
        onDispose {
            Shizuku.removeBinderReceivedListener(receivedListener)
            Shizuku.removeBinderDeadListener(deadListener)
        }
    }

    LaunchedEffect(state) {
        DeviceAdminRecovery.status.collect { latest ->
            state.adminStatus = latest
            if (latest.isOwner) {
                state.transferTargets = withContext(Dispatchers.IO) {
                    DeviceAdminRecovery.getEligibleTransferTargets(context)
                }
            } else {
                state.transferTargets = emptyList()
            }
        }
    }

    return state
}

@StringRes
internal fun adminRoleStatusRes(role: DeviceAdminRecovery.AdminRole): Int = when (role) {
    DeviceAdminRecovery.AdminRole.DEVICE_OWNER -> R.string.settings_device_admin_role_device_owner
    DeviceAdminRecovery.AdminRole.PROFILE_OWNER -> R.string.settings_device_admin_role_profile_owner
    else -> R.string.settings_device_admin_role_device_admin
}

@StringRes
internal fun adminRevokeTitleRes(role: DeviceAdminRecovery.AdminRole): Int = when (role) {
    DeviceAdminRecovery.AdminRole.DEVICE_OWNER -> R.string.settings_device_admin_revoke_device_owner_title
    DeviceAdminRecovery.AdminRole.PROFILE_OWNER -> R.string.settings_device_admin_revoke_profile_owner_title
    else -> R.string.settings_device_admin_revoke_admin_title
}

@StringRes
internal fun adminRevokeSummaryRes(role: DeviceAdminRecovery.AdminRole): Int = when (role) {
    DeviceAdminRecovery.AdminRole.DEVICE_OWNER,
    DeviceAdminRecovery.AdminRole.PROFILE_OWNER -> R.string.settings_device_admin_revoke_summary
    else -> R.string.settings_device_admin_revoke_admin_summary
}

@StringRes
internal fun adminRevokeConfirmMessageRes(role: DeviceAdminRecovery.AdminRole): Int = when (role) {
    DeviceAdminRecovery.AdminRole.DEVICE_OWNER,
    DeviceAdminRecovery.AdminRole.PROFILE_OWNER -> R.string.settings_device_admin_revoke_confirm_message
    else -> R.string.settings_device_admin_revoke_admin_confirm_message
}

@Composable
internal fun settingsCategoryAccent(index: Int): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when (index % 3) {
        0 -> scheme.primaryContainer to scheme.onPrimaryContainer
        1 -> scheme.secondaryContainer to scheme.onSecondaryContainer
        else -> scheme.tertiaryContainer to scheme.onTertiaryContainer
    }
}

@Composable
internal fun SettingsCategoryRow(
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

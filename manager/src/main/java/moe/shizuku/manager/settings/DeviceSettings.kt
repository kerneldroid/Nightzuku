package moe.shizuku.manager.settings

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.control.ControlDialogs
import moe.shizuku.manager.control.ControlPolicyStore
import moe.shizuku.manager.control.ControlSnapshot
import moe.shizuku.manager.control.formatAuditTime
import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.label
import moe.shizuku.manager.utils.EnvironmentUtils

internal enum class DevicePage(@param:StringRes val title: Int, @param:DrawableRes val icon: Int) {
    BOOT(R.string.settings_startup, R.drawable.ic_server_restart),
    ADB(R.string.settings_adb_options_section, R.drawable.ic_wadb_24),
    SECURITY(R.string.settings_security, R.drawable.ic_shield_24),
    AUTOMATION(R.string.settings_automation, R.drawable.ic_terminal_24),
    APPEARANCE(R.string.device_display_language, R.drawable.ic_outline_dark_mode_24);

    companion object {
        fun from(category: SettingsCategory): DevicePage = when (category) {
            SettingsCategory.STARTUP -> BOOT
            SettingsCategory.SECURITY -> SECURITY
            SettingsCategory.AUTOMATION -> AUTOMATION
            SettingsCategory.APPEARANCE, SettingsCategory.LANGUAGE -> APPEARANCE
        }
    }
}

// Resource IDs provide stable keys for the static controls. Users and clients have their own IDs.
internal data class DeviceRow(
    val id: String,
    val title: String,
    val summary: String?,
    val checked: Boolean?,
    val activate: (() -> Unit)?
)

internal class DeviceRows(private val context: Context) {
    val rows = mutableListOf<DeviceRow>()

    fun action(@StringRes title: Int, summary: String? = null, click: () -> Unit) {
        rows += DeviceRow(title.toString(), context.getString(title), summary, null, click)
    }

    fun toggle(@StringRes title: Int, checked: Boolean, hint: String? = null, change: (Boolean) -> Unit) {
        rows += DeviceRow(title.toString(), context.getString(title), hint, checked) { change(!checked) }
    }

    fun text(@StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) context.getString(id) else context.getString(id, *args)

    fun startup(s: SettingsUiState) {
        toggle(R.string.settings_start_on_boot, s.startOnBoot, change = s::updateStartOnBoot)
        if (!s.startOnBoot) return
        val root = s.isRooted && s.bootLaunchMethod == ShizukuSettings.LaunchMethod.ROOT
        val method = when {
            root -> R.string.settings_boot_method_root
            s.isRooted -> R.string.settings_boot_method_wireless
            else -> R.string.settings_boot_method_wireless_only_summary
        }
        action(R.string.settings_boot_method_title, text(method)) { s.showBootMethodDialog = true }
        if (root) return
        action(R.string.settings_boot_timeout_title,
            text(R.string.settings_boot_timeout_summary, s.bootDiscoveryTimeoutSec)) { s.showBootTimeoutDialog = true }
        action(R.string.settings_boot_retries_title,
            text(R.string.settings_boot_retries_summary, s.bootMaxRetries)) { s.showBootRetriesDialog = true }
        toggle(R.string.settings_boot_fallback_notification_title, s.bootFallbackNotification,
            text(R.string.settings_boot_fallback_notification_summary)) {
            ShizukuSettings.setBootFallbackNotificationEnabled(it)
            s.bootFallbackNotification = it
        }
    }

    fun adb(s: SettingsUiState, mode: String, legacyTcp: Boolean) {
        action(R.string.offline_title, mode) { s.showOfflineDialog = true }
        if (legacyTcp) {
            toggle(R.string.settings_adb_tcp_mode_title, s.adbTcpMode,
                text(R.string.settings_adb_tcp_mode_summary, s.adbTcpPort)) {
                ShizukuSettings.setAdbTcpModeEnabled(it)
                s.adbTcpMode = it
            }
            if (s.adbTcpMode) {
                action(R.string.settings_adb_tcp_port_title, s.adbTcpPort.toString()) { s.showAdbTcpPortDialog = true }
            }
        }
        toggle(R.string.settings_adb_disable_wifi_after_start_title, s.disableWifiAdbAfterStart,
            text(R.string.settings_adb_disable_wifi_after_start_summary)) {
            ShizukuSettings.setDisableWifiAdbAfterStartEnabled(it)
            s.disableWifiAdbAfterStart = it
        }
        toggle(R.string.settings_adb_disable_usb_on_stop_title, s.disableUsbAdbOnStop,
            text(R.string.settings_adb_disable_usb_on_stop_summary)) {
            ShizukuSettings.setDisableUsbAdbOnStopEnabled(it)
            s.disableUsbAdbOnStop = it
        }
    }

    fun security(s: SettingsUiState) {
        val policy = s.securityPolicy
        if (!s.serverRunning) {
            action(R.string.settings_security_server_stopped_title,
                text(R.string.settings_security_server_stopped_summary), s::refreshSecurityState)
        } else {
            toggle(R.string.settings_security_pause_access_title, policy.accessPaused,
                text(R.string.settings_security_pause_access_summary)) { value ->
                s.updateSecurityPolicy { it.copy(accessPaused = value) }
            }
            toggle(R.string.settings_security_block_isolated_title, policy.blockIsolatedProfiles,
                text(R.string.settings_security_block_isolated_summary)) { value ->
                s.updateSecurityPolicy { it.copy(blockIsolatedProfiles = value) }
            }
            val delivery = if (policy.binderDeliveryMode == SecurityPolicyState.BINDER_DELIVERY_AUTHORIZED_ONLY) {
                R.string.settings_security_delivery_authorized_only
            } else R.string.settings_security_delivery_all_declared
            action(R.string.settings_security_delivery_mode_title, text(delivery)) { s.showDeliveryModeDialog = true }
            toggle(R.string.settings_security_legacy_wire_title, policy.allowLegacyWire,
                text(R.string.settings_security_legacy_wire_summary)) { value ->
                s.updateSecurityPolicy { it.copy(allowLegacyWire = value) }
            }
            toggle(R.string.settings_security_allow_work_profile_title, policy.allowWorkProfile,
                text(R.string.settings_security_allow_work_profile_summary)) { value ->
                s.updateSecurityPolicy { it.copy(allowWorkProfile = value) }
            }
            toggle(R.string.settings_security_allow_secondary_users_title, policy.allowSecondaryUsers,
                text(R.string.settings_security_allow_secondary_users_summary)) { value ->
                s.updateSecurityPolicy { it.copy(allowSecondaryUsers = value) }
            }
            for (user in s.deviceUsers) {
                val kind = text(when (user.kind) {
                    DeviceUserEntry.KIND_PRIMARY -> R.string.settings_security_user_kind_primary
                    DeviceUserEntry.KIND_WORK_PROFILE -> R.string.settings_security_user_kind_work
                    DeviceUserEntry.KIND_ISOLATED_CONTAINER -> R.string.settings_security_user_kind_isolated
                    else -> R.string.settings_security_user_kind_secondary
                })
                val id = "user-${user.userId}"
                val title = "${user.name} (ID ${user.userId})"
                val reason = when {
                    user.isPrimary -> R.string.settings_security_user_always_allowed
                    user.isIsolated && policy.blockIsolatedProfiles -> R.string.settings_security_user_blocked_by_policy
                    else -> null
                }
                if (reason == null) {
                    rows += DeviceRow(id, title, kind, user.allowed) {
                        s.updateSecurityPolicy { it.withUserAccess(user, !user.allowed) }
                    }
                } else {
                    rows += DeviceRow(id, title, "$kind · ${text(reason)}", null, null)
                }
            }
        }
        if (s.adminStatus.isActive) {
            val role = s.adminStatus.role
            action(adminRevokeTitleRes(role), text(adminRevokeSummaryRes(role))) { s.showRevokeAdminDialog = true }
            if (s.adminStatus.isOwner && s.transferTargets.isNotEmpty()) {
                action(R.string.settings_device_admin_transfer_title,
                    text(R.string.settings_device_admin_transfer_summary)) { s.showTransferPickerDialog = true }
            }
        }
    }

    fun appearance(s: SettingsUiState, language: String, night: String) {
        action(R.string.settings_language, language) { s.showLanguageDialog = true }
        action(rikka.core.R.string.dark_theme, night) { s.showNightDialog = true }
        if (s.nightMode != AppCompatDelegate.MODE_NIGHT_NO) {
            toggle(R.string.settings_black_night_theme, s.blackNightTheme,
                text(R.string.settings_black_night_theme_summary), s::updateBlackNightTheme)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            toggle(R.string.settings_use_system_color, s.useSystemColor, change = s::updateUseSystemColor)
        }
    }

    // Key provisioning and protocol export use the full-size dialogs on TV.
    fun automation(snapshot: ControlSnapshot, dialogs: ControlDialogs?) {
        val config = snapshot.config
        val store = ControlPolicyStore
        val summary = if (config.enabled) {
            text(R.string.settings_automation_status_on, snapshot.clients.count { it.enabled }, snapshot.reloadGeneration)
        } else text(R.string.settings_automation_status_off)
        toggle(R.string.device_automation_enabled, config.enabled, summary) { value ->
            store.updateConfig(context) { it.copy(enabled = value) }
        }
        if (!config.enabled) return
        toggle(R.string.settings_automation_allow_intents_title, config.allowBroadcastIntents,
            text(R.string.settings_automation_allow_intents_summary)) { value ->
            store.updateConfig(context) { it.copy(allowBroadcastIntents = value) }
        }
        if (config.allowBroadcastIntents) {
            toggle(R.string.settings_automation_require_hmac_title, config.requireHmacForIntents,
                text(R.string.settings_automation_require_hmac_summary)) { value ->
                store.updateConfig(context) { it.copy(requireHmacForIntents = value) }
            }
            if (Build.VERSION.SDK_INT >= 34) {
                toggle(R.string.settings_automation_strict_sender_title, config.strictSenderIdentity,
                    text(R.string.settings_automation_strict_sender_summary)) { value ->
                    store.updateConfig(context) { it.copy(strictSenderIdentity = value) }
                }
            }
        }
        action(R.string.settings_automation_action_reload) {
            val updated = store.reload(context)
            Toast.makeText(context, text(R.string.settings_automation_reloaded_toast,
                updated.reloadGeneration), Toast.LENGTH_SHORT).show()
        }
        if (dialogs != null) {
            action(R.string.settings_automation_action_new_key) { dialogs.showCreateDialog = true }
            action(R.string.settings_automation_action_protocol) { dialogs.showProtocolDialog = true }
        }
        for (client in snapshot.clients) {
            val id = "client-${client.keyId}"
            val title = "${client.label} (${client.keyId})"
            val pkg = client.packageName ?: text(R.string.settings_automation_profile_unbound)
            if (dialogs != null) {
                val state = text(if (client.enabled) R.string.tv_state_on else R.string.tv_state_off)
                rows += DeviceRow(id, title, "$pkg · $state", null) { dialogs.managingClient = client }
            } else {
                rows += DeviceRow(id, title, pkg, client.enabled) {
                    store.updateClient(context, client.keyId) { it.copy(enabled = !it.enabled) }
                }
            }
        }
        if (snapshot.auditLog.isNotEmpty()) {
            snapshot.auditLog.take(5).forEachIndexed { index, entry ->
                val result = if (entry.ok) "OK" else "DENY"
                rows += DeviceRow("audit-$index", "[$result] ${entry.command} · ${entry.code}",
                    "${formatAuditTime(entry.timestampMs)} · ${entry.transport} · ${entry.caller}", null, null)
            }
            action(R.string.settings_automation_audit_clear) { store.clearAuditLog(context) }
        }
    }
}

@Composable
internal fun deviceRows(
    page: DevicePage,
    state: SettingsUiState,
    language: String,
    night: String,
    dialogs: ControlDialogs? = null
): List<DeviceRow> {
    val context = LocalContext.current
    val builder = DeviceRows(context)
    when (page) {
        DevicePage.BOOT -> builder.startup(state)
        DevicePage.ADB -> {
            val offline by OfflineRestart.state.collectAsState()
            builder.adb(state, context.getString(offline.mode.label), EnvironmentUtils.supportsLegacyAdbTcp())
        }
        // SettingsUiState follows Binder changes. D-pad focus alone must not poll the server.
        DevicePage.SECURITY -> builder.security(state)
        DevicePage.AUTOMATION -> {
            LaunchedEffect(context) { ControlPolicyStore.initialize(context) }
            val snapshot by ControlPolicyStore.snapshot.collectAsState()
            builder.automation(snapshot, dialogs)
        }
        DevicePage.APPEARANCE -> builder.appearance(state, language, night)
    }
    return builder.rows
}

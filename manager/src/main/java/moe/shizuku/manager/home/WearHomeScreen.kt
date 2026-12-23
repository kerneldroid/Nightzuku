package moe.shizuku.manager.home

import android.os.Build
import moe.shizuku.manager.ui.compose.WearDetail
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.SessionAction
import moe.shizuku.manager.session.SessionPhase
import moe.shizuku.manager.session.actions
import moe.shizuku.manager.session.message
import moe.shizuku.manager.session.standbyLabel
import moe.shizuku.manager.ui.compose.WearScreenScaffold
import moe.shizuku.manager.ui.compose.WearScreenTitle
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.lifecycle.Resource

private data class WatchAction(
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int,
    val hint: String? = null,
    val primary: Boolean = false,
    val destructive: Boolean = false,
    val click: () -> Unit
)

@Composable
internal fun WearHomeScreen(
    serviceResource: Resource<ServiceStatus>?,
    grantedResource: Resource<Int>?,
    localNetworkPermissionState: LocalNetworkPermissionState,
    isPrimaryUser: Boolean,
    isRooted: Boolean,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
    onStop: () -> Unit,
    onManageApps: () -> Unit,
    onTerminal: () -> Unit,
    onStartRoot: () -> Unit,
    onStartWirelessAdb: () -> Unit,
    onPairWirelessAdb: () -> Unit,
    onOpenWirelessGuide: () -> Unit,
    onShowAdbCommand: () -> Unit,
    onOpenAdbHelp: () -> Unit,
    onOpenAdbPermissionHelp: () -> Unit,
    onLearnMore: () -> Unit,
    onCopyDiagnostics: (String) -> Unit,
    onOpenAppInfo: () -> Unit,
    onRequestLocalNetworkPermission: () -> Unit
) {
    val status = serviceResource?.data ?: ServiceStatus()
    val running = status.isRunning
    val offline by OfflineRestart.state.collectAsState()
    val grantedCount = grantedResource?.data ?: 0
    val copyReport = rememberReportCopy(status, grantedCount, localNetworkPermissionState, onCopyDiagnostics)
    val wireless = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || EnvironmentUtils.getAdbTcpPort() > 0
    val needsNetwork = localNetworkPermissionState.required && !localNetworkPermissionState.granted
    var showMore by rememberSaveable { mutableStateOf(false) }
    val spec = rememberTransformationSpec()
    val positions = rememberSaveableStateHolder()
    WearDetail(visible = showMore, onBack = { showMore = false }) { more ->
        val actions = buildList {
            if (more) {
                if (isPrimaryUser && !offline.active) {
                    if (running || wireless || isRooted) {
                        add(WatchAction(R.string.home_adb_button_view_command, R.drawable.ic_adb_24dp, click = onShowAdbCommand))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        add(WatchAction(R.string.home_wireless_adb_view_guide_button, R.drawable.ic_wadb_24, click = onOpenWirelessGuide))
                    }
                    add(WatchAction(R.string.home_adb_button_view_help, R.drawable.ic_outline_info_24, click = onOpenAdbHelp))
                }
                add(WatchAction(R.string.home_diagnostics_copy, R.drawable.ic_content_copy_24, click = copyReport))
                add(WatchAction(R.string.device_system_settings, R.drawable.ic_outline_open_in_new_24, click = onOpenAppInfo))
                add(WatchAction(R.string.home_learn_more_title, R.drawable.ic_learn_more_24dp, click = onLearnMore))
                add(WatchAction(R.string.device_about, R.drawable.ic_outline_info_24, click = onAbout))
            } else {
                if (!offline.active && running) {
                    if (status.permission) {
                        add(WatchAction(R.string.device_apps, R.drawable.ic_system_icon,
                            pluralStringResource(R.plurals.home_app_management_authorized_apps_count, grantedCount, grantedCount),
                            primary = true, click = onManageApps))
                        add(WatchAction(R.string.device_terminal, R.drawable.ic_terminal_24, click = onTerminal))
                    } else {
                        add(WatchAction(R.string.app_management_dialog_adb_is_limited_title, R.drawable.ic_warning_24,
                            stringResource(R.string.home_adb_button_view_help), primary = true, click = onOpenAdbPermissionHelp))
                    }
                }
                for (action in offline.actions(isPrimaryUser, running, status.uid)) {
                    add(WatchAction(action.label, action.icon, primary = action == SessionAction.RESUME,
                        destructive = action == SessionAction.END, click = action::perform))
                }
                if (!running && !offline.active && isPrimaryUser) {
                    if (isRooted) add(WatchAction(R.string.device_start_root, R.drawable.ic_root_24dp,
                        primary = true, click = onStartRoot))
                    if (wireless && needsNetwork) {
                        add(WatchAction(R.string.home_local_network_title, R.drawable.ic_wadb_24,
                            stringResource(R.string.home_local_network_grant), primary = !isRooted, click = onRequestLocalNetworkPermission))
                    }
                    if (wireless) {
                        add(WatchAction(R.string.device_start_wireless, R.drawable.ic_wadb_24,
                            primary = !isRooted && !needsNetwork, click = onStartWirelessAdb))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        add(WatchAction(R.string.adb_pairing, R.drawable.ic_baseline_link_24, click = onPairWirelessAdb))
                    }
                    if (!wireless && !isRooted) {
                        add(WatchAction(R.string.home_adb_button_view_command, R.drawable.ic_adb_24dp,
                            primary = true, click = onShowAdbCommand))
                    }
                }
                add(WatchAction(R.string.settings_title, R.drawable.ic_action_settings_24dp, click = onSettings))
                add(WatchAction(R.string.menu_more_options, R.drawable.ic_more_vert_24) { showMore = true })
                if (running && !offline.active) {
                    add(WatchAction(R.string.action_stop, R.drawable.ic_close_24, destructive = true, click = onStop))
                }
            }
        }
        positions.SaveableStateProvider(if (more) "options" else "home") {
            WearScreenScaffold(edgeButton = {
                EdgeButton(onClick = if (more) ({ showMore = false }) else onRefresh, buttonSize = EdgeButtonSize.Small) {
                    Icon(
                        painterResource(if (more) R.drawable.ic_arrow_back_24 else R.drawable.ic_server_restart),
                        contentDescription = stringResource(if (more) R.string.tv_action_back else R.string.home_refresh)
                    )
                }
            }) { scroll, padding ->
                TransformingLazyColumn(
                    state = scroll,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = padding,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    item(key = "header") {
                        WearScreenTitle(
                            icon = if (more) R.drawable.ic_more_vert_24 else R.drawable.ic_monochrome,
                            title = stringResource(if (more) R.string.menu_more_options else R.string.app_name),
                            iconSize = if (more) 18.dp else 30.dp,
                            modifier = Modifier.transformedHeight(this, spec),
                            transformation = SurfaceTransformation(spec)
                        )
                    }
                    if (!more) {
                        item(key = "status") {
                            val label = when {
                                offline.active -> stringResource(checkNotNull(offline.message))
                                running -> stringResource(R.string.device_running)
                                else -> stringResource(R.string.device_stopped)
                            }
                            val detail = when (offline.phase) {
                                SessionPhase.STANDBY -> offline.standbyLabel()
                                SessionPhase.STARTING, SessionPhase.STOPPING -> null
                                SessionPhase.FAILED, SessionPhase.EXPIRED -> stringResource(checkNotNull(offline.message))
                                else -> if (running) {
                                    "${if (status.uid == 0) "Root" else "ADB"} · UID ${status.uid}"
                                } else "v${BuildConfig.VERSION_NAME.substringBefore(".r")} · Android ${Build.VERSION.RELEASE}"
                            }
                            Text(
                                text = listOfNotNull(label, detail).joinToString("\n"),
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    for (action in actions) {
                        item(key = action.label) {
                            Button(
                                onClick = action.click,
                                modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                                transformation = SurfaceTransformation(spec),
                                colors = when {
                                    action.destructive -> ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                        iconColor = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    action.primary -> ButtonDefaults.buttonColors()
                                    else -> ButtonDefaults.filledTonalButtonColors()
                                },
                                icon = { Icon(painterResource(action.icon), null, Modifier.size(20.dp)) },
                                label = { Text(stringResource(action.label)) },
                                secondaryLabel = action.hint?.let { hint -> { Text(hint) } }
                            )
                        }
                    }
                }
            }
        }
    }
}

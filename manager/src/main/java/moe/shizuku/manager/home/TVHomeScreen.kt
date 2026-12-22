@file:OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)

package moe.shizuku.manager.home

import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.actions
import moe.shizuku.manager.session.message
import moe.shizuku.manager.session.standbyLabel
import moe.shizuku.manager.session.SessionPhase
import moe.shizuku.manager.session.SessionAction
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Text as TvText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvActionCard
import moe.shizuku.manager.ui.compose.TvMenuButton
import moe.shizuku.manager.ui.compose.TvSecondaryButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvStaticCard
import moe.shizuku.manager.ui.compose.TvStatusTag
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.SmartLogManager
import rikka.lifecycle.Resource

@Composable
internal fun TVHomeScreen(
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
    onRequestLocalNetworkPermission: () -> Unit
) {
    val context = LocalContext.current
    val status = serviceResource?.data ?: ServiceStatus()
    val grantedCount = grantedResource?.data ?: 0
    val running = status.isRunning
    val offline by OfflineRestart.state.collectAsState()
    val adbPermission = status.permission
    val canUseWirelessAdb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || EnvironmentUtils.getAdbTcpPort() > 0
    val smartLogState by SmartLogManager.uiState.collectAsState()
    val diagnosticsSummary = remember(status, grantedCount, localNetworkPermissionState, smartLogState) {
        buildDiagnosticsCardSummary(context, status, grantedCount, localNetworkPermissionState, smartLogState)
    }
    val diagnostics by produceState(
        initialValue = diagnosticsSummary,
        key1 = status,
        key2 = grantedCount,
        key3 = Triple(localNetworkPermissionState, smartLogState, context)
    ) {
        value = withContext(Dispatchers.IO) {
            buildDiagnostics(context, status, grantedCount, localNetworkPermissionState)
        }
    }

    val lazyListState = rememberLazyListState()
    val initialFocusRequester = remember { FocusRequester() }
    val refreshFocusRequester = remember { FocusRequester() }
    val resumeFocusRequester = remember { FocusRequester() }
    val primaryTargetIsManageApps = adbPermission && running
    val primaryTargetIsRoot = !primaryTargetIsManageApps && isPrimaryUser && isRooted
    val primaryTargetIsWireless = !primaryTargetIsManageApps && !primaryTargetIsRoot && isPrimaryUser && canUseWirelessAdb
    val primaryTargetIsAdbCommand = !primaryTargetIsManageApps && !primaryTargetIsRoot && !primaryTargetIsWireless && isPrimaryUser

    val targetItemIndex: Int? = remember(
        adbPermission,
        running,
        isPrimaryUser,
        isRooted,
        canUseWirelessAdb
    ) {
        var idx = 1 // 0 is Status Banner
        if (adbPermission) {
            if (primaryTargetIsManageApps) return@remember idx
            idx += 1 // 2-column Quick Actions row
        }
        if (running && !adbPermission) {
            idx += 1 // ADB limited warning card
        }
        if (isPrimaryUser) {
            idx += 1 // Start section header
            if (isRooted) {
                if (primaryTargetIsRoot) return@remember idx
                idx += 1
            }
            if (canUseWirelessAdb) {
                if (primaryTargetIsWireless) return@remember idx
                idx += 1
            }
            if (primaryTargetIsAdbCommand) return@remember idx
        }
        null
    }

    LaunchedEffect(running, adbPermission, offline.phase) {
        if (offline.phase == SessionPhase.STANDBY && isPrimaryUser) {
            lazyListState.scrollToItem(0)
            withFrameNanos { }
            runCatching { resumeFocusRequester.requestFocus() }
        } else if (running && adbPermission) {
            lazyListState.scrollToItem(0)
            withFrameNanos { }
            val focused = runCatching {
                initialFocusRequester.requestFocus(focusDirection = FocusDirection.Enter)
            }.getOrDefault(false)
            if (!focused) {
                runCatching { refreshFocusRequester.requestFocus() }
            }
        } else {
            lazyListState.scrollToItem(0)
            withFrameNanos { }
            runCatching { refreshFocusRequester.requestFocus() }
        }
    }

    val statusAccent = if (running || offline.active) {
        TvMaterialTheme.colorScheme.primary
    } else {
        TvMaterialTheme.colorScheme.error
    }
    val shortVersion = BuildConfig.VERSION_NAME.substringBefore(".r")
    val sidebarSubtitle = if (running) {
        val mode = if (status.uid == 0) "Root" else "ADB"
        "$mode · $shortVersion"
    } else {
        shortVersion
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.app_name),
        subtitle = sidebarSubtitle,
        headerIcon = R.drawable.ic_monochrome,
        headerIconSize = 54.dp,
        statusAccentColor = statusAccent,
        sidebarContent = {
            TvMenuButton(
                icon = R.drawable.ic_server_restart,
                label = R.string.home_refresh,
                onClick = onRefresh,
                modifier = Modifier.focusRequester(refreshFocusRequester)
            )
            TvMenuButton(
                icon = R.drawable.ic_action_settings_24dp,
                label = R.string.settings_title,
                onClick = onSettings
            )
            TvMenuButton(
                icon = R.drawable.ic_outline_info_24,
                label = R.string.action_about,
                onClick = onAbout
            )
            offline.actions(isPrimaryUser, running, status.uid).forEach { action ->
                TvMenuButton(
                    icon = action.icon,
                    label = action.label,
                    onClick = action::perform,
                    modifier = if (action == SessionAction.RESUME) Modifier.focusRequester(resumeFocusRequester) else Modifier
                )
            }
            if (running && !offline.active) {
                Spacer(Modifier.height(4.dp))
                TvMenuButton(
                    icon = R.drawable.ic_close_24,
                    label = R.string.action_stop,
                    onClick = onStop
                )
            }
        }
    ) {
        LazyColumn(
            state = lazyListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                TvStatusBanner(
                    status = status,
                    grantedCount = grantedCount
                )
            }

            if (adbPermission) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        TvQuickActionCard(
                            icon = R.drawable.ic_system_icon,
                            title = if (running) {
                                context.resources.getQuantityString(
                                    R.plurals.home_app_management_authorized_apps_count,
                                    grantedCount,
                                    grantedCount
                                )
                            } else {
                                stringResource(R.string.home_app_management_title)
                            },
                            body = if (running) {
                                stringResource(R.string.home_app_management_view_authorized_apps)
                            } else {
                                stringResource(R.string.home_status_service_not_running, stringResource(R.string.app_name))
                            },
                            enabled = running,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .then(
                                    if (primaryTargetIsManageApps) {
                                        Modifier.focusRequester(initialFocusRequester)
                                    } else {
                                        Modifier
                                    }
                                ),
                            onClick = onManageApps
                        )
                        TvQuickActionCard(
                            icon = R.drawable.ic_terminal_24,
                            title = stringResource(R.string.home_terminal_title),
                            body = if (running) {
                                stringResource(R.string.home_terminal_description)
                            } else {
                                stringResource(R.string.home_status_service_not_running, stringResource(R.string.app_name))
                            },
                            enabled = running,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            onClick = onTerminal
                        )
                    }
                }
            }

            if (running && !adbPermission) {
                item {
                    TvStaticInfoCard(
                        icon = R.drawable.ic_warning_24,
                        title = stringResource(R.string.home_adb_is_limited_title),
                        body = stringResource(R.string.home_adb_is_limited_description),
                        danger = true
                    ) {
                        TvActionButton(onClick = onOpenAdbPermissionHelp) {
                            TvText(stringResource(R.string.home_adb_button_view_help))
                        }
                    }
                }
            }

            if (isPrimaryUser && !offline.active) {
                item {
                    TvSectionHeader(text = stringResource(R.string.home_adb_title))
                }
                val rootRestart = running && status.uid == 0
                if (isRooted) {
                    item {
                        TvRootCard(
                            restart = rootRestart,
                            onStartRoot = onStartRoot,
                            primaryButtonModifier = if (primaryTargetIsRoot) {
                                Modifier.focusRequester(initialFocusRequester)
                            } else {
                                Modifier
                            }
                        )
                    }
                }
                if (canUseWirelessAdb) {
                    item {
                        TvWirelessAdbCard(
                            onStartWirelessAdb = onStartWirelessAdb,
                            onPairWirelessAdb = onPairWirelessAdb,
                            onOpenWirelessGuide = onOpenWirelessGuide,
                            primaryButtonModifier = if (primaryTargetIsWireless) {
                                Modifier.focusRequester(initialFocusRequester)
                            } else {
                                Modifier
                            }
                        )
                    }
                }
                item {
                    TvAdbCommandCard(
                        onShowAdbCommand = onShowAdbCommand,
                        onOpenAdbHelp = onOpenAdbHelp,
                        primaryButtonModifier = if (primaryTargetIsAdbCommand) {
                            Modifier.focusRequester(initialFocusRequester)
                        } else {
                            Modifier
                        }
                    )
                }
                if (!isRooted) {
                    item {
                        TvRootCard(
                            restart = rootRestart,
                            onStartRoot = onStartRoot
                        )
                    }
                }
            }

            if (localNetworkPermissionState.required && !localNetworkPermissionState.granted) {
                item {
                    TvStaticInfoCard(
                        icon = R.drawable.ic_warning_24,
                        title = stringResource(R.string.home_local_network_title),
                        body = stringResource(
                            R.string.home_local_network_description,
                            localNetworkPermissionState.label
                        ),
                        danger = true
                    ) {
                        TvActionButton(onClick = onRequestLocalNetworkPermission) {
                            TvText(stringResource(R.string.home_local_network_grant))
                        }
                    }
                }
            }

            item {
                TvSectionHeader(text = stringResource(R.string.home_diagnostics_title))
            }

            item {
                TvDiagnosticsCard(
                    diagnostics = diagnostics,
                    onCopyDiagnostics = { onCopyDiagnostics(diagnostics) }
                )
            }

            item {
                TvSimpleActionCard(
                    icon = R.drawable.ic_learn_more_24dp,
                    title = stringResource(R.string.home_learn_more_title),
                    body = stringResource(R.string.home_learn_more_description),
                    onClick = onLearnMore
                )
            }
        }
    }
}

@Composable
private fun TvStatusBanner(
    status: ServiceStatus,
    grantedCount: Int
) {
    val context = LocalContext.current
    val running = status.isRunning
    val offline by OfflineRestart.state.collectAsState()
    val title = if (offline.active) {
        stringResource(checkNotNull(offline.message))
    } else if (running) {
        stringResource(R.string.home_status_service_is_running, stringResource(R.string.app_name))
    } else {
        stringResource(R.string.home_status_service_not_running, stringResource(R.string.app_name))
    }
    val summary = when (offline.phase) {
        SessionPhase.STANDBY -> offline.standbyLabel()
        SessionPhase.STARTING, SessionPhase.STOPPING -> stringResource(R.string.offline_title)
        SessionPhase.FAILED, SessionPhase.EXPIRED -> stringResource(checkNotNull(offline.message))
        else -> remember(status, running) { buildServiceSummary(context, status) }
    }

    TvStaticCard(
        danger = !running && !offline.active,
        accent = running,
        shape = TvShapes.Card
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(TvShapes.IconBox)
                    .background(
                        if (running || offline.active) {
                            TvMaterialTheme.colorScheme.primary
                        } else {
                            TvMaterialTheme.colorScheme.error
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                ShizukuIcon(
                    icon = when {
                        offline.active -> R.drawable.ic_standby_24
                        running -> R.drawable.ic_server_ok_24dp
                        else -> R.drawable.ic_server_error_24dp
                    },
                    tint = if (running || offline.active) {
                        TvMaterialTheme.colorScheme.onPrimary
                    } else {
                        TvMaterialTheme.colorScheme.onError
                    },
                    modifier = Modifier.size(26.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = TvMaterialTheme.colorScheme.onSurface
                )
                if (summary.isNotBlank()) {
                    TvText(
                        text = summary,
                        style = TvMaterialTheme.typography.bodySmall,
                        color = TvMaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (running) {
                        val modeLabel = if (status.uid == 0) "UID 0 · Root" else "UID ${status.uid} · ADB"
                        TvStatusTag(label = modeLabel, accent = true)
                        TvStatusTag(label = "Apps: $grantedCount")
                        TvStatusTag(label = "Android ${Build.VERSION.RELEASE}")
                    } else {
                        TvStatusTag(label = "Android ${Build.VERSION.RELEASE}", danger = !offline.active)
                    }
                }
            }
        }
    }
}

@Composable
private fun TvQuickActionCard(
    @DrawableRes icon: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    TvActionCard(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = TvShapes.Card
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(TvShapes.IconBox)
                    .background(TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)),
                contentAlignment = Alignment.Center
            ) {
                ShizukuIcon(
                    icon = icon,
                    tint = TvMaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TvText(
                    text = body,
                    style = TvMaterialTheme.typography.bodySmall,
                    color = TvMaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun TvRootCard(
    restart: Boolean,
    onStartRoot: () -> Unit,
    primaryButtonModifier: Modifier = Modifier
) {
    val buttonLabel = if (restart) R.string.home_root_button_restart else R.string.home_root_button_start
    TvStaticInfoCard(
        icon = R.drawable.ic_root_24dp,
        title = htmlToPlainText(stringResource(R.string.home_root_title)),
        body = htmlToPlainText(stringResource(R.string.home_root_description, "Don't kill my app"))
    ) {
        TvActionButton(
            onClick = onStartRoot,
            modifier = primaryButtonModifier
        ) {
            TvText(stringResource(buttonLabel))
        }
    }
}

@Composable
private fun TvWirelessAdbCard(
    onStartWirelessAdb: () -> Unit,
    onPairWirelessAdb: () -> Unit,
    onOpenWirelessGuide: () -> Unit,
    primaryButtonModifier: Modifier = Modifier
) {
    val body = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        htmlToPlainText(stringResource(R.string.home_wireless_adb_description))
    } else {
        htmlToPlainText(stringResource(R.string.home_wireless_adb_description_pre_11))
    }
    TvStaticInfoCard(
        icon = R.drawable.ic_wadb_24,
        title = htmlToPlainText(stringResource(R.string.home_wireless_adb_title)),
        body = body
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TvActionButton(
                onClick = onStartWirelessAdb,
                modifier = primaryButtonModifier
            ) {
                TvText(stringResource(R.string.home_root_button_start))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                TvSecondaryButton(onClick = onPairWirelessAdb) {
                    TvText(stringResource(R.string.adb_pairing))
                }
                TvSecondaryButton(onClick = onOpenWirelessGuide) {
                    TvText(stringResource(R.string.home_wireless_adb_view_guide_button))
                }
            }
        }
    }
}

@Composable
private fun TvAdbCommandCard(
    onShowAdbCommand: () -> Unit,
    onOpenAdbHelp: () -> Unit,
    primaryButtonModifier: Modifier = Modifier
) {
    TvStaticInfoCard(
        icon = R.drawable.ic_adb_24dp,
        title = htmlToPlainText(stringResource(R.string.home_adb_title)),
        body = htmlToPlainText(stringResource(R.string.home_adb_description, Helps.ADB.get()))
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TvActionButton(
                onClick = onShowAdbCommand,
                modifier = primaryButtonModifier
            ) {
                TvText(stringResource(R.string.home_adb_button_view_command))
            }
            TvSecondaryButton(onClick = onOpenAdbHelp) {
                TvText(stringResource(R.string.home_adb_button_view_help))
            }
        }
    }
}

@Composable
private fun TvDiagnosticsCard(
    diagnostics: String,
    onCopyDiagnostics: () -> Unit
) {
    TvStaticInfoCard(
        icon = R.drawable.ic_outline_info_24,
        title = stringResource(R.string.home_diagnostics_title),
        body = diagnostics
    ) {
        TvSecondaryButton(onClick = onCopyDiagnostics) {
            TvText(stringResource(R.string.home_diagnostics_copy))
        }
    }
}

@Composable
private fun TvSimpleActionCard(
    @DrawableRes icon: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    TvActionCard(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled
    ) {
        TvHomeCardBody(
            icon = icon,
            title = title,
            body = body,
            danger = false
        )
    }
}

@Composable
private fun TvStaticInfoCard(
    @DrawableRes icon: Int,
    title: String,
    body: String,
    danger: Boolean = false,
    actions: (@Composable () -> Unit)? = null
) {
    TvStaticCard(danger = danger) {
        TvHomeCardBody(
            icon = icon,
            title = title,
            body = body,
            danger = danger,
            actions = actions
        )
    }
}

@Composable
private fun TvHomeCardBody(
    @DrawableRes icon: Int,
    title: String,
    body: String,
    danger: Boolean,
    actions: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(TvShapes.IconBox)
                .background(
                    if (danger) {
                        TvMaterialTheme.colorScheme.error
                    } else {
                        TvMaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            ShizukuIcon(
                icon = icon,
                tint = if (danger) {
                    TvMaterialTheme.colorScheme.onError
                } else {
                    TvMaterialTheme.colorScheme.onPrimaryContainer
                },
                modifier = Modifier.size(22.dp)
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TvText(
                text = title,
                style = TvMaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            if (body.isNotBlank()) {
                TvText(
                    text = body,
                    style = TvMaterialTheme.typography.bodySmall,
                    color = if (danger) {
                        TvMaterialTheme.colorScheme.onErrorContainer
                    } else {
                        TvMaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            if (actions != null) {
                Spacer(Modifier.height(4.dp))
                actions()
            }
        }
    }
}

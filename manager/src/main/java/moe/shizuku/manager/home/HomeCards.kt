@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.home

import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.actions
import moe.shizuku.manager.session.message
import moe.shizuku.manager.session.standbyLabel
import moe.shizuku.manager.session.SessionPhase
import androidx.compose.material3.FilledTonalButton
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AppSettingsAlt
import androidx.compose.material.icons.rounded.DeveloperMode
import androidx.compose.material.icons.rounded.Feedback
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.admin.DeviceAdminRecovery
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.settings.adminRoleStatusRes
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.SettingsSectionHeader
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.SmartLogManager
import rikka.lifecycle.Resource
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants

internal data class LocalNetworkPermissionState(
    val permission: String?,
    val required: Boolean,
    val granted: Boolean
) {
    val label: String
        get() = permission?.substringAfterLast('.') ?: "none"
}

internal data class HeroAction(
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int,
    val onClick: () -> Unit
)

@Composable
internal fun HomeScreen(
    serviceResource: Resource<ServiceStatus>?,
    grantedResource: Resource<Int>?,
    localNetworkPermissionState: LocalNetworkPermissionState,
    adminStatus: DeviceAdminRecovery.AdminStatus = DeviceAdminRecovery.AdminStatus(),
    isPrimaryUser: Boolean,
    isRooted: Boolean,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    onOpenSecuritySettings: () -> Unit = onSettings,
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
    onOpenSmartLogs: () -> Unit = {},
    onOpenDeveloperOptions: () -> Unit = {},
    onOpenAppInfo: () -> Unit = {},
    onReportIssue: () -> Unit = {},
    onRequestLocalNetworkPermission: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val isWatch = androidx.compose.runtime.remember(context) { moe.shizuku.manager.utils.EnvironmentUtils.isWatch(context) }
    val isTv = androidx.compose.runtime.remember(context) { moe.shizuku.manager.utils.EnvironmentUtils.isTV(context) }
    if (isWatch) {
        moe.shizuku.manager.ui.compose.WearShizukuTheme {
            WearHomeScreen(
                serviceResource = serviceResource,
                grantedResource = grantedResource,
                localNetworkPermissionState = localNetworkPermissionState,
                isPrimaryUser = isPrimaryUser,
                isRooted = isRooted,
                onRefresh = onRefresh,
                onSettings = onSettings,
                onAbout = onAbout,
                onStop = onStop,
                onManageApps = onManageApps,
                onTerminal = onTerminal,
                onStartRoot = onStartRoot,
                onStartWirelessAdb = onStartWirelessAdb,
                onPairWirelessAdb = onPairWirelessAdb,
                onOpenWirelessGuide = onOpenWirelessGuide,
                onShowAdbCommand = onShowAdbCommand,
                onOpenAdbHelp = onOpenAdbHelp,
                onOpenAdbPermissionHelp = onOpenAdbPermissionHelp,
                onLearnMore = onLearnMore,
                onCopyDiagnostics = onCopyDiagnostics,
                onOpenAppInfo = onOpenAppInfo,
                onRequestLocalNetworkPermission = onRequestLocalNetworkPermission
            )
        }
    } else if (isTv) {
        moe.shizuku.manager.ui.compose.TvShizukuTheme {
            TVHomeScreen(
                serviceResource = serviceResource,
                grantedResource = grantedResource,
                localNetworkPermissionState = localNetworkPermissionState,
                isPrimaryUser = isPrimaryUser,
                isRooted = isRooted,
                onRefresh = onRefresh,
                onSettings = onSettings,
                onAbout = onAbout,
                onStop = onStop,
                onManageApps = onManageApps,
                onTerminal = onTerminal,
                onStartRoot = onStartRoot,
                onStartWirelessAdb = onStartWirelessAdb,
                onPairWirelessAdb = onPairWirelessAdb,
                onOpenWirelessGuide = onOpenWirelessGuide,
                onShowAdbCommand = onShowAdbCommand,
                onOpenAdbHelp = onOpenAdbHelp,
                onOpenAdbPermissionHelp = onOpenAdbPermissionHelp,
                onLearnMore = onLearnMore,
                onCopyDiagnostics = onCopyDiagnostics,
                onOpenAppInfo = onOpenAppInfo,
                onRequestLocalNetworkPermission = onRequestLocalNetworkPermission
            )
        }
    } else {
        PhoneHomeScreen(
            serviceResource = serviceResource,
            grantedResource = grantedResource,
            localNetworkPermissionState = localNetworkPermissionState,
            adminStatus = adminStatus,
            isPrimaryUser = isPrimaryUser,
            isRooted = isRooted,
            onRefresh = onRefresh,
            onSettings = onSettings,
            onOpenSecuritySettings = onOpenSecuritySettings,
            onAbout = onAbout,
            onStop = onStop,
            onManageApps = onManageApps,
            onTerminal = onTerminal,
            onStartRoot = onStartRoot,
            onStartWirelessAdb = onStartWirelessAdb,
            onPairWirelessAdb = onPairWirelessAdb,
            onOpenWirelessGuide = onOpenWirelessGuide,
            onShowAdbCommand = onShowAdbCommand,
            onOpenAdbHelp = onOpenAdbHelp,
            onOpenAdbPermissionHelp = onOpenAdbPermissionHelp,
            onLearnMore = onLearnMore,
            onCopyDiagnostics = onCopyDiagnostics,
            onOpenSmartLogs = onOpenSmartLogs,
            onOpenDeveloperOptions = onOpenDeveloperOptions,
            onOpenAppInfo = onOpenAppInfo,
            onReportIssue = onReportIssue,
            onRequestLocalNetworkPermission = onRequestLocalNetworkPermission
        )
    }
}

@Composable internal fun PhoneHomeScreen(
    serviceResource: Resource<ServiceStatus>?,
    grantedResource: Resource<Int>?,
    localNetworkPermissionState: LocalNetworkPermissionState,
    adminStatus: DeviceAdminRecovery.AdminStatus = DeviceAdminRecovery.AdminStatus(),
    isPrimaryUser: Boolean,
    isRooted: Boolean,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    onOpenSecuritySettings: () -> Unit = onSettings,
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
    onOpenSmartLogs: () -> Unit = {},
    onOpenDeveloperOptions: () -> Unit = {},
    onOpenAppInfo: () -> Unit = {},
    onReportIssue: () -> Unit = {},
    onRequestLocalNetworkPermission: () -> Unit
) {
    val context = LocalContext.current
    val status = serviceResource?.data ?: ServiceStatus()
    val grantedCount = grantedResource?.data ?: 0
    val running = status.isRunning
    val offline by OfflineRestart.state.collectAsState()
    val adbPermission = status.permission
    val canUseWirelessAdb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || EnvironmentUtils.getAdbTcpPort() > 0
    val scope = rememberCoroutineScope()
    var isRefreshing by remember { mutableStateOf(false) }
    val pullToRefreshState = rememberPullToRefreshState()
    val smartLogState by SmartLogManager.uiState.collectAsState()
    val localNetworkMissing = localNetworkPermissionState.required && !localNetworkPermissionState.granted
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                },
                actions = {
                    IconButton(onClick = onSettings) {
                        ShizukuIcon(
                            icon = R.drawable.ic_action_settings_24dp,
                            contentDescription = stringResource(R.string.settings_title)
                        )
                    }
                    var menuExpanded by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            ShizukuIcon(
                                icon = R.drawable.ic_more_vert_24,
                                contentDescription = stringResource(R.string.menu_more_options)
                            )
                        }
                        DropdownMenuPopup(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            DropdownMenuGroup(
                                shapes = MenuDefaults.groupShape(0, 2)
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.development_settings)) },
                                    trailingContent = {
                                        Icon(
                                            imageVector = Icons.Rounded.DeveloperMode,
                                            contentDescription = null,
                                            modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                        )
                                    },
                                    shape = MenuDefaults.itemShape(0, 2).shape,
                                    onClick = {
                                        menuExpanded = false
                                        onOpenDeveloperOptions()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.home_menu_app_info)) },
                                    trailingContent = {
                                        Icon(
                                            imageVector = Icons.Rounded.AppSettingsAlt,
                                            contentDescription = null,
                                            modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                        )
                                    },
                                    shape = MenuDefaults.itemShape(1, 2).shape,
                                    onClick = {
                                        menuExpanded = false
                                        onOpenAppInfo()
                                    }
                                )
                            }
                            Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                            DropdownMenuGroup(
                                shapes = MenuDefaults.groupShape(1, 2)
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.home_menu_report_issue)) },
                                    trailingContent = {
                                        Icon(
                                            imageVector = Icons.Rounded.Feedback,
                                            contentDescription = null,
                                            modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                        )
                                    },
                                    shape = MenuDefaults.itemShape(0, 2).shape,
                                    onClick = {
                                        menuExpanded = false
                                        onReportIssue()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.action_about)) },
                                    trailingContent = {
                                        Icon(
                                            imageVector = Icons.Rounded.Info,
                                            contentDescription = null,
                                            modifier = Modifier.size(MenuDefaults.TrailingIconSize)
                                        )
                                    },
                                    shape = MenuDefaults.itemShape(1, 2).shape,
                                    onClick = {
                                        menuExpanded = false
                                        onAbout()
                                    }
                                )
                            }
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            PullToRefreshBox(
                modifier = Modifier.fillMaxSize(),
                isRefreshing = isRefreshing,
                onRefresh = {
                    scope.launch {
                        isRefreshing = true
                        onRefresh()
                        delay(450L)
                        isRefreshing = false
                    }
                },
                state = pullToRefreshState,
                indicator = {}
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                top = 8.dp,
                end = 16.dp,
                bottom = 32.dp + navBarBottom
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                if (adminStatus.isActive) {
                    val innerCorner = MaterialTheme.shapes.extraSmall.topStart
                    val heroTopShape = MaterialTheme.shapes.extraExtraLarge.copy(
                        bottomStart = innerCorner,
                        bottomEnd = innerCorner
                    )
                    val adminBottomShape = MaterialTheme.shapes.extraExtraLarge.copy(
                        topStart = innerCorner,
                        topEnd = innerCorner
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        StatusHero(
                            serviceResource = serviceResource,
                            status = status,
                            isPrimaryUser = isPrimaryUser,
                            isRooted = isRooted,
                            canUseWirelessAdb = canUseWirelessAdb,
                            shape = heroTopShape,
                            onStop = onStop,
                            onStartRoot = onStartRoot,
                            onStartWirelessAdb = onStartWirelessAdb,
                            onShowAdbCommand = onShowAdbCommand
                        )
                        DeviceAdminActiveCard(
                            role = adminStatus.role,
                            shape = adminBottomShape,
                            onOpenSecuritySettings = onOpenSecuritySettings
                        )
                    }
                } else {
                    StatusHero(
                        serviceResource = serviceResource,
                        status = status,
                        isPrimaryUser = isPrimaryUser,
                        isRooted = isRooted,
                        canUseWirelessAdb = canUseWirelessAdb,
                        onStop = onStop,
                        onStartRoot = onStartRoot,
                        onStartWirelessAdb = onStartWirelessAdb,
                        onShowAdbCommand = onShowAdbCommand
                    )
                }
            }

            if (adbPermission) {
                item {
                    val manageTitle = if (running) {
                        context.resources.getQuantityString(
                            R.plurals.home_app_management_authorized_apps_count,
                            grantedCount,
                            grantedCount
                        )
                    } else {
                        stringResource(R.string.home_app_management_title)
                    }
                    val manageBody = if (running) {
                        stringResource(R.string.home_app_management_view_authorized_apps)
                    } else {
                        stringResource(R.string.home_status_service_not_running, stringResource(R.string.app_name))
                    }
                    HomeGroup(title = stringResource(R.string.home_section_manage)) {
                        HomeRow(
                            index = 0,
                            count = 2,
                            icon = R.drawable.ic_system_icon,
                            title = manageTitle,
                            summary = manageBody,
                            enabled = running,
                            onClick = onManageApps
                        )
                        HomeRow(
                            index = 1,
                            count = 2,
                            icon = R.drawable.ic_terminal_24,
                            title = stringResource(R.string.home_terminal_title),
                            summary = if (running) {
                                stringResource(R.string.home_terminal_description)
                            } else {
                                stringResource(R.string.home_status_service_not_running, stringResource(R.string.app_name))
                            },
                            enabled = running,
                            onClick = onTerminal
                        )
                    }
                }
            }

            if (running && !adbPermission) {
                item {
                    AdbLimitedCard(onOpenAdbPermissionHelp = onOpenAdbPermissionHelp)
                }
            }

            if (isPrimaryUser && !offline.active) {
                val rootRestart = running && status.uid == 0
                val canPair = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                val wirelessRows = if (canUseWirelessAdb) 1 + if (canPair) 2 else 0 else 0
                val count = 2 + wirelessRows
                val wirelessIndex = if (isRooted) 1 else 0
                val commandIndex = wirelessIndex + wirelessRows
                item {
                    HomeGroup(title = stringResource(R.string.home_section_start), compact = true) {
                        if (isRooted) {
                            HomeRootRow(
                                index = 0,
                                count = count,
                                restart = rootRestart,
                                onStartRoot = onStartRoot,
                                compact = true
                            )
                        }
                        if (canUseWirelessAdb) {
                            HomeWirelessRow(
                                index = wirelessIndex,
                                count = count,
                                onStartWirelessAdb = onStartWirelessAdb,
                                compact = true
                            )
                            if (canPair) {
                                HomePairingRow(
                                    index = wirelessIndex + 1,
                                    count = count,
                                    onPairWirelessAdb = onPairWirelessAdb,
                                    compact = true
                                )
                                HomeGuideRow(
                                    index = wirelessIndex + 2,
                                    count = count,
                                    onOpenWirelessGuide = onOpenWirelessGuide,
                                    compact = true
                                )
                            }
                        }
                        HomeAdbCommandRow(
                            index = commandIndex,
                            count = count,
                            onShowAdbCommand = onShowAdbCommand,
                            onOpenAdbHelp = onOpenAdbHelp,
                            compact = true
                        )
                        if (!isRooted) {
                            HomeRootRow(
                                index = count - 1,
                                count = count,
                                restart = rootRestart,
                                onStartRoot = onStartRoot,
                                compact = true
                            )
                        }
                    }
                }
            }

            val infoCount = if (localNetworkMissing) 3 else 2
            item {
                HomeGroup(title = stringResource(R.string.home_section_info)) {
                    if (localNetworkMissing) {
                        HomeRow(
                            index = 0,
                            count = infoCount,
                            icon = R.drawable.ic_warning_24,
                            title = stringResource(R.string.home_local_network_title),
                            summary = stringResource(
                                R.string.home_local_network_description,
                                localNetworkPermissionState.label
                            ),
                            showChevron = false,
                            onClick = onRequestLocalNetworkPermission,
                            headerAction = {
                                HomeRowButton(
                                    label = R.string.home_local_network_grant,
                                    icon = R.drawable.ic_settings_outline_24dp
                                )
                            }
                        )
                    }
                    HomeRow(
                        index = if (localNetworkMissing) 1 else 0,
                        count = infoCount,
                        icon = if (smartLogState.snapshots.isNotEmpty()) R.drawable.ic_warning_24 else R.drawable.ic_outline_info_24,
                        title = stringResource(R.string.home_diagnostics_title),
                        summary = null,
                        summaryContent = {
                            DiagnosticsCardSummary(
                                status = status,
                                grantedCount = grantedCount,
                                localNetworkPermissionState = localNetworkPermissionState,
                                smartLogState = smartLogState
                            )
                        },
                        showChevron = false,
                        onClick = onOpenSmartLogs,
                        headerAction = {
                            HomeRowButton(
                                label = R.string.home_diagnostics_copy,
                                icon = R.drawable.ic_content_copy_24,
                                onClick = {
                                    scope.launch {
                                        val report = withContext(Dispatchers.IO) {
                                            buildDiagnostics(
                                                context,
                                                status,
                                                grantedCount,
                                                localNetworkPermissionState
                                            )
                                        }
                                        onCopyDiagnostics(report)
                                    }
                                },
                                iconOnly = true
                            )
                        }
                    )
                    HomeRow(
                        index = infoCount - 1,
                        count = infoCount,
                        icon = R.drawable.ic_learn_more_24dp,
                        title = stringResource(R.string.home_learn_more_title),
                        summary = stringResource(R.string.home_learn_more_description),
                        onClick = onLearnMore
                    )
                }
            }
                }
            }
            PullToRefreshDefaults.LoadingIndicator(
                state = pullToRefreshState,
                isRefreshing = isRefreshing,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp)
            )
        }
    }
}

@Composable
internal fun StatusHero(
    serviceResource: Resource<ServiceStatus>?,
    status: ServiceStatus,
    isPrimaryUser: Boolean,
    isRooted: Boolean,
    canUseWirelessAdb: Boolean,
    shape: Shape = MaterialTheme.shapes.extraExtraLarge,
    onStop: () -> Unit,
    onStartRoot: () -> Unit,
    onStartWirelessAdb: () -> Unit,
    onShowAdbCommand: () -> Unit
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
    val container by animateColorAsState(
        targetValue = if (running) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "status_hero_container"
    )
    val cta = when {
        offline.active -> null
        running -> HeroAction(R.string.action_stop, R.drawable.ic_close_24, onStop)
        !isPrimaryUser -> null
        isRooted -> HeroAction(R.string.home_root_button_start, R.drawable.ic_server_start_24dp, onStartRoot)
        canUseWirelessAdb -> HeroAction(R.string.home_root_button_start, R.drawable.ic_server_start_24dp, onStartWirelessAdb)
        else -> HeroAction(R.string.home_adb_button_view_command, R.drawable.ic_code_24dp, onShowAdbCommand)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = container,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            run {
                val isRunning = running
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Surface(
                        modifier = Modifier.size(40.dp),
                        shape = CircleShape,
                        color = if (isRunning) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            ShizukuIcon(
                                icon = when {
                                    offline.active -> R.drawable.ic_standby_24
                                    isRunning -> R.drawable.ic_server_ok_24dp
                                    else -> R.drawable.ic_server_error_24dp
                                },
                                contentDescription = null,
                                tint = if (isRunning) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isRunning) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        if (summary.isNotBlank()) {
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isRunning) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }

            if (running && status.uid == 2000) {
                HeroFactChip(
                    text = stringResource(
                        if (status.permission) R.string.home_hero_adb_full else R.string.home_hero_adb_limited
                    ),
                    container = MaterialTheme.colorScheme.primary,
                    content = MaterialTheme.colorScheme.onPrimary
                )
            }

            offline.actions(isPrimaryUser, running, status.uid).forEach { action ->
                FilledTonalButton(
                    onClick = action::perform,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.extraLargeIncreased
                ) {
                    ShizukuIcon(icon = action.icon, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(action.label))
                }
            }
            if (serviceResource == null || offline.phase == SessionPhase.STOPPING ||
                offline.phase == SessionPhase.STARTING
            ) {
                LoadingIndicator(Modifier.size(32.dp))
            } else if (cta != null) {
                Button(
                    onClick = cta.onClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.extraLargeIncreased
                ) {
                    ShizukuIcon(
                        icon = cta.icon,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(cta.label),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
internal fun HeroFactChip(
    text: String,
    container: Color,
    content: Color
) {
    Surface(
        shape = CircleShape,
        color = container,
        contentColor = content
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
internal fun AdbLimitedCard(
    onOpenAdbPermissionHelp: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLargeIncreased,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShizukuIcon(
                    icon = R.drawable.ic_warning_24,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(24.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.home_adb_is_limited_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.home_adb_is_limited_description),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            Button(
                onClick = onOpenAdbPermissionHelp,
                shape = MaterialTheme.shapes.largeIncreased,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) {
                ShizukuIcon(
                    icon = R.drawable.ic_help_outline_24dp,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.home_adb_button_view_help))
            }
        }
    }
}

@Composable
internal fun DeviceAdminActiveCard(
    role: DeviceAdminRecovery.AdminRole,
    shape: Shape = MaterialTheme.shapes.extraLargeIncreased,
    onOpenSecuritySettings: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShizukuIcon(
                    icon = R.drawable.ic_warning_24,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(24.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(adminRoleStatusRes(role)),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.home_device_admin_active_summary),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            Button(
                onClick = onOpenSecuritySettings,
                shape = MaterialTheme.shapes.largeIncreased,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) {
                ShizukuIcon(
                    icon = R.drawable.ic_shield_24,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.home_device_admin_manage))
            }
        }
    }
}

@Composable
internal fun HomeGroup(
    title: String,
    compact: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp)) {
        SettingsSectionHeader(title)
        Column(
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            content = content
        )
    }
}

@Composable
internal fun HomeRow(
    index: Int,
    count: Int,
    @DrawableRes icon: Int,
    title: String,
    summary: String?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null,
    headerAction: @Composable (() -> Unit)? = null,
    summaryContent: (@Composable () -> Unit)? = null,
    compact: Boolean = false
) {
    SettingsItem(
        index = index,
        count = count,
        title = title,
        modifier = modifier,
        enabled = enabled,
        icon = icon,
        summary = summary,
        showChevron = showChevron,
        onClick = onClick,
        headerAction = headerAction,
        summaryContent = summaryContent,
        compact = compact
    )
}

@Composable
private fun HomeRowButton(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    onClick: (() -> Unit)? = null,
    iconOnly: Boolean = false
) {
    val text = stringResource(label)
    val tint = if (iconOnly) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
    val interactionModifier = if (onClick != null) {
        Modifier
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }
    val sizeModifier = when {
        iconOnly -> Modifier.size(28.dp)
        onClick != null -> Modifier
            .widthIn(min = 48.dp)
            .heightIn(min = 28.dp)
            .padding(horizontal = 8.dp, vertical = 2.dp)
        else -> Modifier
            .heightIn(min = 24.dp)
            .padding(start = 8.dp)
    }
    Row(
        modifier = interactionModifier.then(sizeModifier),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ShizukuIcon(
            icon = icon,
            contentDescription = if (iconOnly) text else null,
            tint = tint,
            modifier = Modifier.size(if (iconOnly) 20.dp else 18.dp)
        )
        if (!iconOnly) {
            Text(
                text = text,
                color = tint,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun HomeRootRow(
    index: Int,
    count: Int,
    restart: Boolean,
    onStartRoot: () -> Unit,
    compact: Boolean = false
) {
    HomeRow(
        index = index,
        count = count,
        compact = compact,
        icon = R.drawable.ic_root_24dp,
        title = htmlStringResource(R.string.home_root_title),
        summary = htmlStringResource(
            R.string.home_root_description,
            "Don't kill my app"
        ),
        showChevron = false,
        onClick = onStartRoot,
        headerAction = {
            HomeRowButton(
                label = if (restart) R.string.home_root_button_restart else R.string.home_root_button_start,
                icon = if (restart) R.drawable.ic_server_restart else R.drawable.ic_server_start_24dp
            )
        }
    )
}

@Composable
internal fun HomeWirelessRow(
    index: Int,
    count: Int,
    onStartWirelessAdb: () -> Unit,
    compact: Boolean = false
) {
    val body = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        htmlStringResource(R.string.home_wireless_adb_description)
    } else {
        htmlStringResource(R.string.home_wireless_adb_description_pre_11)
    }

    HomeRow(
        index = index,
        count = count,
        compact = compact,
        icon = R.drawable.ic_wadb_24,
        title = htmlStringResource(R.string.home_wireless_adb_title),
        summary = body,
        showChevron = false,
        onClick = onStartWirelessAdb,
        headerAction = {
            HomeRowButton(
                label = R.string.home_root_button_start,
                icon = R.drawable.ic_server_start_24dp
            )
        }
    )
}

@Composable
internal fun HomePairingRow(
    index: Int,
    count: Int,
    onPairWirelessAdb: () -> Unit,
    compact: Boolean = false
) {
    HomeRow(
        index = index,
        count = count,
        compact = compact,
        icon = R.drawable.ic_numeric_1_circle_outline_24,
        title = stringResource(R.string.adb_pairing),
        summary = null,
        onClick = onPairWirelessAdb
    )
}

@Composable
internal fun HomeGuideRow(
    index: Int,
    count: Int,
    onOpenWirelessGuide: () -> Unit,
    compact: Boolean = false
) {
    HomeRow(
        index = index,
        count = count,
        compact = compact,
        icon = R.drawable.ic_help_outline_24dp,
        title = stringResource(R.string.home_wireless_adb_view_guide_button),
        summary = null,
        onClick = onOpenWirelessGuide
    )
}

@Composable
internal fun HomeAdbCommandRow(
    index: Int,
    count: Int,
    onShowAdbCommand: () -> Unit,
    onOpenAdbHelp: () -> Unit,
    compact: Boolean = false
) {
    HomeRow(
        index = index,
        count = count,
        compact = compact,
        icon = R.drawable.ic_adb_24dp,
        title = htmlStringResource(R.string.home_adb_title),
        summary = htmlStringResource(R.string.home_adb_description, Helps.ADB.get()),
        showChevron = false,
        onClick = onShowAdbCommand,
        headerAction = {
            HomeRowButton(
                label = R.string.home_adb_button_view_help,
                icon = R.drawable.ic_help_outline_24dp,
                onClick = onOpenAdbHelp
            )
        }
    )
}

@Composable
internal fun htmlStringResource(@StringRes id: Int, vararg formatArgs: Any): String {
    val raw = stringResource(id, *formatArgs)
    return remember(raw) { htmlToPlainText(raw) }
}

internal fun htmlToPlainText(value: String): String {
    return HtmlCompat.fromHtml(value, HtmlCompat.FROM_HTML_MODE_LEGACY).toString().trim()
}

internal fun buildServiceSummary(context: android.content.Context, status: ServiceStatus): String {
    if (!status.isRunning) return ""

    val user = if (status.uid == 0) "root" else "adb"
    // Show the real release version of the installed app/server instead of the stale
    // API constants (which reported "13.6" while the app was already "13.7.1").
    val version = BuildConfig.VERSION_NAME.substringBefore(".r")
    val latestVersion = "${Shizuku.getLatestServiceVersion()}.${ShizukuApiConstants.SERVER_PATCH_VERSION}"
    val raw = if (
        status.apiVersion != Shizuku.getLatestServiceVersion() ||
        status.patchVersion != ShizukuApiConstants.SERVER_PATCH_VERSION
    ) {
        context.getString(R.string.home_status_service_version_update, user, version, latestVersion)
    } else {
        context.getString(R.string.home_status_service_version, user, version)
    }
    return htmlToPlainText(raw)
}

// Only generate the full report on explicit request. Repeated D-pad presses share one job.
@Composable
internal fun rememberReportCopy(
    status: ServiceStatus,
    grantedCount: Int,
    network: LocalNetworkPermissionState,
    copy: (String) -> Unit
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    return {
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    val report = withContext(Dispatchers.IO) { buildDiagnostics(context, status, grantedCount, network) }
                    copy(report)
                } finally {
                    busy = false
                }
            }
        }
    }
}

@androidx.annotation.WorkerThread
internal fun buildDiagnostics(
    context: android.content.Context,
    status: ServiceStatus,
    grantedCount: Int,
    localNetworkPermissionState: LocalNetworkPermissionState
): String {
    val localNetwork = if (localNetworkPermissionState.required) {
        "${localNetworkPermissionState.label}: " +
                if (localNetworkPermissionState.granted) "granted" else "missing"
    } else {
        "not required"
    }
    return SmartLogManager.buildFullReport(
        context = context,
        status = status,
        grantedCount = grantedCount,
        localNetworkLabel = localNetwork
    )
}

@Composable
private fun DiagnosticsCardSummary(
    status: ServiceStatus,
    grantedCount: Int,
    localNetworkPermissionState: LocalNetworkPermissionState,
    smartLogState: SmartLogManager.SmartLogUiState
) {
    val context = LocalContext.current
    val versionName = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrDefault(BuildConfig.VERSION_NAME)
    }
    val hasErrors = smartLogState.snapshots.isNotEmpty()
    val smartStatusLine = if (hasErrors) {
        stringResource(
            R.string.smart_log_home_summary_errors,
            smartLogState.snapshots.size,
            smartLogState.totalErrorEvents
        )
    } else {
        stringResource(R.string.smart_log_home_summary_clean)
    }
    val localNetwork = if (localNetworkPermissionState.required) {
        "${localNetworkPermissionState.label}: " +
            if (localNetworkPermissionState.granted) "granted" else "missing"
    } else {
        "not required"
    }
    val serviceValue = if (status.isRunning) "running (uid ${status.uid})" else "stopped"
    val adbValue = "${if (status.permission) "full" else "limited"} • $grantedCount apps"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = smartStatusLine,
            style = MaterialTheme.typography.bodySmall,
            color = if (hasErrors) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DiagnosticsLine("App", "${stringResource(R.string.app_name)} $versionName (${BuildConfig.VERSION_CODE})")
            DiagnosticsLine("Android", "${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT} / ${Build.VERSION.CODENAME}")
            DiagnosticsLine("Service", serviceValue, monospace = true)
            DiagnosticsLine("SELinux", status.seContext ?: "unknown", monospace = true)
            DiagnosticsLine("ADB", adbValue)
            DiagnosticsLine("Net", localNetwork)
        }
    }
}

@Composable
private fun DiagnosticsLine(
    label: String,
    value: String,
    monospace: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            modifier = Modifier.width(56.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

internal fun buildDiagnosticsCardSummary(
    context: android.content.Context,
    status: ServiceStatus,
    grantedCount: Int,
    localNetworkPermissionState: LocalNetworkPermissionState,
    smartLogState: SmartLogManager.SmartLogUiState
): String {
    val versionName = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrDefault(BuildConfig.VERSION_NAME)
    val localNetwork = if (localNetworkPermissionState.required) {
        "${localNetworkPermissionState.label}: " +
                if (localNetworkPermissionState.granted) "granted" else "missing"
    } else {
        "not required"
    }
    val smartStatusLine = if (smartLogState.snapshots.isNotEmpty()) {
        context.getString(
            R.string.smart_log_home_summary_errors,
            smartLogState.snapshots.size,
            smartLogState.totalErrorEvents
        )
    } else {
        context.getString(R.string.smart_log_home_summary_clean)
    }

    return buildString {
        appendLine(smartStatusLine)
        appendLine("App: ${context.getString(R.string.app_name)} $versionName (${BuildConfig.VERSION_CODE})")
        appendLine("Android: ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT} / ${Build.VERSION.CODENAME}")
        appendLine("Service: ${if (status.isRunning) "running (uid ${status.uid})" else "stopped"}")
        appendLine("SELinux: ${status.seContext ?: "unknown"}")
        appendLine("ADB: ${if (status.permission) "full" else "limited"} • Apps: $grantedCount")
        appendLine("Net: $localNetwork")
    }.trim()
}

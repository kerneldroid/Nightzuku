package moe.shizuku.manager.home

import moe.shizuku.manager.session.OfflineRestart
import moe.shizuku.manager.session.actions
import moe.shizuku.manager.session.message
import moe.shizuku.manager.session.standbyLabel
import moe.shizuku.manager.session.SessionPhase
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.material3.Button as WearButton
import androidx.wear.compose.material3.ButtonDefaults as WearButtonDefaults
import androidx.wear.compose.material3.CardDefaults as WearCardDefaults
import androidx.wear.compose.material3.EdgeButton as WearEdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton as WearFilledTonalButton
import androidx.wear.compose.material3.Icon as WearIcon
import androidx.wear.compose.material3.MaterialTheme as WearMaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text as WearText
import androidx.wear.compose.material3.TitleCard as WearTitleCard
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.ui.compose.WearScreenScaffold
import moe.shizuku.manager.ui.compose.WearScreenTitle
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.lifecycle.Resource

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
    onRequestLocalNetworkPermission: () -> Unit
) {
    val status = serviceResource?.data ?: ServiceStatus()
    val running = status.isRunning
    val offline by OfflineRestart.state.collectAsState()
    val grantedCount = grantedResource?.data ?: 0
    val canUseWirelessAdb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || EnvironmentUtils.getAdbTcpPort() > 0
    val appVersion = BuildConfig.VERSION_NAME.substringBefore(".r")
    val modeLabel = if (status.uid == 0) "Root" else "ADB"
    val transformationSpec = rememberTransformationSpec()

    WearScreenScaffold(
        edgeButton = {
            WearEdgeButton(
                onClick = onRefresh,
                buttonSize = EdgeButtonSize.Small
            ) {
                WearIcon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.home_refresh),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    ) { state, contentPadding ->
        TransformingLazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item {
                WearScreenTitle(
                    icon = R.drawable.ic_monochrome,
                    title = stringResource(R.string.app_name),
                    iconSize = 30.dp,
                    modifier = Modifier.transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec)
                )
            }

            item {
                WearTitleCard(
                    onClick = onRefresh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    colors = if (running) {
                        WearCardDefaults.cardColors(
                            containerColor = WearMaterialTheme.colorScheme.primaryContainer,
                            titleColor = WearMaterialTheme.colorScheme.onPrimaryContainer,
                            subtitleColor = WearMaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                            contentColor = WearMaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                        )
                    } else {
                        WearCardDefaults.cardColors(
                            containerColor = WearMaterialTheme.colorScheme.surfaceContainer,
                            titleColor = WearMaterialTheme.colorScheme.onSurface,
                            subtitleColor = WearMaterialTheme.colorScheme.onSurfaceVariant,
                            contentColor = WearMaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    title = {
                        WearText(
                            text = if (offline.active) {
                                stringResource(checkNotNull(offline.message))
                            } else if (running) {
                                stringResource(R.string.home_status_service_is_running, stringResource(R.string.app_name))
                            } else {
                                stringResource(R.string.home_status_service_not_running, stringResource(R.string.app_name))
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    subtitle = {
                        WearText(
                            text = if (offline.phase == SessionPhase.STANDBY) {
                                offline.standbyLabel()
                            } else if (running) {
                                "$appVersion · $modeLabel · UID ${status.uid}"
                            } else {
                                "v$appVersion · Android ${Build.VERSION.RELEASE}"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }

            if (offline.phase == SessionPhase.FAILED || offline.phase == SessionPhase.EXPIRED) {
                item { WearText(stringResource(checkNotNull(offline.message))) }
            }
            offline.actions(isPrimaryUser, running, status.uid).forEach { action ->
                item {
                    WearFilledTonalButton(
                        onClick = action::perform,
                        modifier = Modifier.fillMaxWidth().transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        label = { WearText(stringResource(action.label)) }
                    )
                }
            }
            if (running) {
                item {
                    WearButton(
                        onClick = onManageApps,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        icon = {
                            WearIcon(
                                imageVector = Icons.Rounded.Apps,
                                contentDescription = null
                            )
                        },
                        label = {
                            WearText(
                                text = stringResource(R.string.home_app_management_title),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        secondaryLabel = {
                            WearText(
                                text = "Apps: $grantedCount",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }

                item {
                    WearFilledTonalButton(
                        onClick = onTerminal,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        icon = {
                            WearIcon(
                                imageVector = Icons.Rounded.Terminal,
                                contentDescription = null
                            )
                        },
                        label = {
                            WearText(
                                text = stringResource(R.string.home_terminal_title),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            } else if (!offline.active) {
                if (isRooted) {
                    item {
                        WearButton(
                            onClick = onStartRoot,
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec),
                            transformation = SurfaceTransformation(transformationSpec),
                            icon = {
                                WearIcon(
                                    imageVector = Icons.Rounded.PlayArrow,
                                    contentDescription = null
                                )
                            },
                            label = {
                                WearText(
                                    text = stringResource(R.string.home_root_button_start),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
                if (canUseWirelessAdb) {
                    item {
                        WearButton(
                            onClick = onStartWirelessAdb,
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec),
                            transformation = SurfaceTransformation(transformationSpec),
                            icon = {
                                WearIcon(
                                    imageVector = Icons.Rounded.Usb,
                                    contentDescription = null
                                )
                            },
                            label = {
                                WearText(
                                    text = stringResource(R.string.home_wireless_adb_title),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        item {
                            WearFilledTonalButton(
                                onClick = onPairWirelessAdb,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .transformedHeight(this, transformationSpec),
                                transformation = SurfaceTransformation(transformationSpec),
                                icon = {
                                    WearIcon(
                                        imageVector = Icons.Rounded.Link,
                                        contentDescription = null
                                    )
                                },
                                label = {
                                    WearText(
                                        text = stringResource(R.string.adb_pairing),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            )
                        }
                    }
                }
                item {
                    WearFilledTonalButton(
                        onClick = onShowAdbCommand,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        icon = {
                            WearIcon(
                                imageVector = Icons.Rounded.Terminal,
                                contentDescription = null
                            )
                        },
                        label = {
                            WearText(
                                text = stringResource(R.string.home_adb_button_view_command),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }

            item {
                WearFilledTonalButton(
                    onClick = onSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    icon = {
                        WearIcon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = null
                        )
                    },
                    label = {
                        WearText(
                            text = stringResource(R.string.settings_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }

            item {
                WearFilledTonalButton(
                    onClick = onAbout,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec),
                    icon = {
                        WearIcon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null
                        )
                    },
                    label = {
                        WearText(
                            text = stringResource(R.string.action_about),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }

            if (running && !offline.active) {
                item {
                    WearFilledTonalButton(
                        onClick = onStop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        colors = WearButtonDefaults.filledTonalButtonColors(
                            containerColor = WearMaterialTheme.colorScheme.errorContainer,
                            contentColor = WearMaterialTheme.colorScheme.onErrorContainer,
                            iconColor = WearMaterialTheme.colorScheme.onErrorContainer
                        ),
                        icon = {
                            WearIcon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = null
                            )
                        },
                        label = {
                            WearText(
                                text = stringResource(R.string.action_stop),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }
        }
    }
}

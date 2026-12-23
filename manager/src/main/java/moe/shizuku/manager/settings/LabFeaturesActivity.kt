@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.AlertDialog as WearAlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults as WearAlertDialogDefaults
import androidx.wear.compose.material3.EdgeButton as WearEdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.Button as WearButton
import androidx.wear.compose.material3.FilledTonalButton as WearFilledTonalButton
import androidx.wear.compose.material3.Icon as WearIcon
import androidx.wear.compose.material3.SwitchButton as WearSwitchButton
import androidx.wear.compose.material3.Text as WearText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.ui.compose.SettingsItem
import moe.shizuku.manager.ui.compose.SettingsSection
import moe.shizuku.manager.ui.compose.SettingsSwitchItem
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme
import moe.shizuku.manager.ui.compose.ShizukuLazyScaffold
import rikka.shizuku.Shizuku

class LabFeaturesActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            if (moe.shizuku.manager.utils.EnvironmentUtils.isTV(this@LabFeaturesActivity)) {
                moe.shizuku.manager.ui.compose.TvShizukuTheme {
                    TvLabMenuScreen(onNavigateUp = { finish() })
                }
                return@setContent
            }

            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            val nightDogEnabled by NightDogClient.enabledState.collectAsState()
            var showNightDogDialog by remember { mutableStateOf(false) }

            val watchdogStatus by NightDogClient.watchdogStatus.collectAsState()

            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) {
                    NightDogClient.isEnabled()
                    NightDogClient.refreshWatchdogStatus()
                }
            }

            DisposableEffect(Unit) {
                val receivedListener = Shizuku.OnBinderReceivedListener {
                    scope.launch(Dispatchers.IO) {
                        NightDogClient.isEnabled()
                        NightDogClient.refreshWatchdogStatus()
                    }
                }
                Shizuku.addBinderReceivedListener(receivedListener)
                onDispose {
                    Shizuku.removeBinderReceivedListener(receivedListener)
                }
            }

            val statusSummary = if (watchdogStatus?.started == true) {
                stringResource(
                    R.string.nightdog_status_active_summary,
                    watchdogStatus?.boundServicesCount ?: 0,
                    watchdogStatus?.totalRebinds ?: 0
                )
            } else {
                stringResource(R.string.nightdog_status_inactive_summary)
            }

            fun refreshTelemetry() {
                scope.launch {
                    val status = withContext(Dispatchers.IO) {
                        NightDogClient.refreshWatchdogStatus()
                    }
                    val msg = if (status?.started == true) {
                        context.getString(
                            R.string.nightdog_status_active_summary,
                            status.boundServicesCount,
                            status.totalRebinds
                        )
                    } else {
                        context.getString(R.string.nightdog_status_inactive_summary)
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }

            fun setNightDogEnabledAsync(enabled: Boolean) {
                scope.launch(Dispatchers.IO) {
                    NightDogClient.setEnabled(enabled)
                }
            }

            val isWatch = moe.shizuku.manager.utils.EnvironmentUtils.isWatch(this@LabFeaturesActivity)
            if (isWatch) {
                moe.shizuku.manager.ui.compose.WearShizukuTheme {
                    val transformationSpec = rememberTransformationSpec()
                    moe.shizuku.manager.ui.compose.WearScreenScaffold { state, contentPadding ->
                        androidx.wear.compose.foundation.lazy.TransformingLazyColumn(
                            state = state,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = contentPadding,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            item {
                                moe.shizuku.manager.ui.compose.WearScreenTitle(
                                    icon = Icons.Rounded.Code,
                                    title = stringResource(R.string.lab_features_title),
                                    modifier = Modifier.transformedHeight(this, transformationSpec),
                                    transformation = SurfaceTransformation(transformationSpec)
                                )
                            }
                            item {
                                WearSwitchButton(
                                    checked = nightDogEnabled,
                                    onCheckedChange = { enabled ->
                                        if (enabled) {
                                            showNightDogDialog = true
                                        } else {
                                            setNightDogEnabledAsync(false)
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .transformedHeight(this, transformationSpec),
                                    transformation = SurfaceTransformation(transformationSpec),
                                    label = {
                                        WearText(text = stringResource(R.string.nightdog_title))
                                    },
                                    secondaryLabel = {
                                        WearText(text = stringResource(R.string.nightdog_summary))
                                    },
                                    icon = {
                                        WearIcon(
                                            imageVector = Icons.Rounded.Shield,
                                            contentDescription = null
                                        )
                                    }
                                )
                            }
                            item {
                                WearFilledTonalButton(
                                    onClick = { refreshTelemetry() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .transformedHeight(this, transformationSpec),
                                    transformation = SurfaceTransformation(transformationSpec),
                                    label = {
                                        WearText(text = stringResource(R.string.home_refresh))
                                    },
                                    secondaryLabel = {
                                        WearText(text = statusSummary)
                                    },
                                    icon = {
                                        WearIcon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                )
                            }
                        }
                    }

                    if (showNightDogDialog) {
                        WearAlertDialog(
                            visible = true,
                            onDismissRequest = { showNightDogDialog = false },
                            title = { WearText(stringResource(R.string.nightdog_title)) },
                            text = { WearText(stringResource(R.string.nightdog_description)) },
                            confirmButton = {
                                WearAlertDialogDefaults.ConfirmButton(
                                    onClick = {
                                        showNightDogDialog = false
                                        setNightDogEnabledAsync(true)
                                    }
                                )
                            },
                            dismissButton = {
                                WearAlertDialogDefaults.DismissButton(
                                    onClick = { showNightDogDialog = false }
                                )
                            }
                        )
                    }
                }
            } else {
                ShizukuExpressiveTheme {
                    ShizukuLazyScaffold(
                        title = stringResource(R.string.lab_features_title),
                        onNavigateUp = { finish() }
                    ) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                                SettingsSwitchItem(
                                    index = 0,
                                    count = 2,
                                    icon = R.drawable.ic_shield_24,
                                    title = stringResource(R.string.nightdog_title),
                                    summary = stringResource(R.string.nightdog_summary),
                                    checked = nightDogEnabled,
                                    onCheckedChange = { enabled ->
                                        if (enabled) {
                                            showNightDogDialog = true
                                        } else {
                                            setNightDogEnabledAsync(false)
                                        }
                                    }
                                )

                                SettingsItem(
                                    index = 1,
                                    count = 2,
                                    icon = R.drawable.ic_server_restart,
                                    title = stringResource(R.string.home_refresh),
                                    summary = statusSummary,
                                    showChevron = false,
                                    onClick = { refreshTelemetry() }
                                )
                            }
                        }
                    }

                    if (showNightDogDialog) {
                        AlertDialog(
                            onDismissRequest = { showNightDogDialog = false },
                            title = { Text(stringResource(R.string.nightdog_title)) },
                            text = { Text(stringResource(R.string.nightdog_description)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    showNightDogDialog = false
                                    setNightDogEnabledAsync(true)
                                }) {
                                    Text(stringResource(android.R.string.ok))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showNightDogDialog = false }) {
                                    Text(stringResource(android.R.string.cancel))
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

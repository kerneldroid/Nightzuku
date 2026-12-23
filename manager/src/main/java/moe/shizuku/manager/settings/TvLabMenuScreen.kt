@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme as TvMaterialTheme
import androidx.tv.material3.Text as TvText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvDialog
import moe.shizuku.manager.ui.compose.TvSecondaryButton
import moe.shizuku.manager.ui.compose.TvSettingsClickRow
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvToggleCard
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout
import rikka.shizuku.Shizuku

@Composable
fun TvLabMenuScreen(
    onNavigateUp: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nightDogEnabled by NightDogClient.enabledState.collectAsState()
    var showNightDogDialog by remember { mutableStateOf(false) }

    val nightDogFocusRequester = remember { FocusRequester() }
    var lastDialogTrigger by remember { mutableStateOf<FocusRequester?>(null) }

    val watchdogStatus by NightDogClient.watchdogStatus.collectAsState()
    val isWatchdogActive = watchdogStatus?.started == true

    LaunchedEffect(Unit) {
        runCatching { nightDogFocusRequester.requestFocus() }
        withContext(Dispatchers.IO) {
            NightDogClient.isEnabled()
            NightDogClient.refreshWatchdogStatus()
        }
    }

    LaunchedEffect(showNightDogDialog) {
        if (!showNightDogDialog) {
            val target = lastDialogTrigger
            if (target != null) {
                runCatching { target.requestFocus() }
                lastDialogTrigger = null
            }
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

    val statusSummary = if (isWatchdogActive) {
        stringResource(
            R.string.nightdog_status_active_summary,
            watchdogStatus?.boundServicesCount ?: 0,
            watchdogStatus?.totalRebinds ?: 0
        )
    } else {
        stringResource(R.string.nightdog_status_inactive_summary)
    }

    TvTwoPaneLayout(
        title = stringResource(R.string.lab_features_title),
        headerIcon = R.drawable.ic_code_24dp,
        statusAccentColor = TvMaterialTheme.colorScheme.onSurfaceVariant,
        sidebarContent = {
            TvBackButton(onClick = onNavigateUp)
        }
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 28.dp, top = 28.dp, end = 48.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                TvToggleCard(
                    title = stringResource(R.string.nightdog_title),
                    summary = stringResource(R.string.nightdog_summary),
                    checked = nightDogEnabled,
                    icon = R.drawable.ic_shield_24,
                    shape = TvShapes.ListItem,
                    modifier = Modifier.focusRequester(nightDogFocusRequester),
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            lastDialogTrigger = nightDogFocusRequester
                            showNightDogDialog = true
                        } else {
                            scope.launch(Dispatchers.IO) {
                                NightDogClient.setEnabled(false)
                            }
                        }
                    }
                )
            }

            item {
                TvSettingsClickRow(
                    title = stringResource(R.string.home_refresh),
                    summary = statusSummary,
                    icon = R.drawable.ic_server_restart,
                    onClick = {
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
                )
            }
        }
    }

    if (showNightDogDialog) {
        val confirmFocusRequester = remember { FocusRequester() }
        TvDialog(
            onDismissRequest = { showNightDogDialog = false },
            title = { TvText(stringResource(R.string.nightdog_title)) },
            text = { TvText(stringResource(R.string.nightdog_description)) },
            initialFocusRequester = confirmFocusRequester,
            confirmButton = {
                TvActionButton(
                    onClick = {
                        showNightDogDialog = false
                        scope.launch(Dispatchers.IO) {
                            NightDogClient.setEnabled(true)
                        }
                    },
                    modifier = Modifier.focusRequester(confirmFocusRequester)
                ) {
                    TvText(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TvSecondaryButton(onClick = { showNightDogDialog = false }) {
                    TvText(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

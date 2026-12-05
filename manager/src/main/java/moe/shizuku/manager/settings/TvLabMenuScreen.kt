@file:OptIn(ExperimentalTvMaterial3Api::class)

package moe.shizuku.manager.settings

import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvActionCard
import moe.shizuku.manager.ui.compose.TvBackButton
import moe.shizuku.manager.ui.compose.TvDialog
import moe.shizuku.manager.ui.compose.TvSecondaryButton
import moe.shizuku.manager.ui.compose.TvSectionHeader
import moe.shizuku.manager.ui.compose.TvShapes
import moe.shizuku.manager.ui.compose.TvStatusTag
import moe.shizuku.manager.ui.compose.TvToggleCard
import moe.shizuku.manager.ui.compose.TvTwoPaneLayout
import rikka.shizuku.Shizuku

@Composable
fun TvLabMenuScreen(
    onNavigateUp: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var nightDogEnabled by remember { mutableStateOf(NightDogClient.isEnabled()) }
    var showNightDogDialog by remember { mutableStateOf(false) }

    val nightDogFocusRequester = remember { FocusRequester() }
    var lastDialogTrigger by remember { mutableStateOf<FocusRequester?>(null) }

    val watchdogStatus by NightDogClient.watchdogStatus.collectAsState()
    val isWatchdogActive = watchdogStatus?.started == true

    LaunchedEffect(Unit) {
        NightDogClient.refreshWatchdogStatus()
        runCatching { nightDogFocusRequester.requestFocus() }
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
            nightDogEnabled = NightDogClient.isEnabled()
            NightDogClient.refreshWatchdogStatus()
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
        subtitle = stringResource(R.string.nightdog_section_title),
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
                TvSectionHeader(text = stringResource(R.string.nightdog_section_title))
            }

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
                            NightDogClient.setEnabled(false)
                            nightDogEnabled = false
                        }
                    }
                )
            }

            item {
                TvLabActionRow(
                    title = stringResource(R.string.home_refresh),
                    summary = statusSummary,
                    isActive = isWatchdogActive,
                    icon = R.drawable.ic_server_restart,
                    onClick = {
                        scope.launch {
                            val status = NightDogClient.refreshWatchdogStatus()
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
                        nightDogEnabled = true
                        NightDogClient.setEnabled(true)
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

@Composable
private fun TvLabActionRow(
    title: String,
    summary: String,
    isActive: Boolean,
    @DrawableRes icon: Int,
    onClick: () -> Unit
) {
    TvActionCard(
        onClick = onClick,
        selected = isActive,
        shape = TvShapes.ListItem
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(TvShapes.IconBox)
                    .background(
                        if (isActive) {
                            TvMaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                        } else {
                            TvMaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f)
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                ShizukuIcon(
                    icon = icon,
                    modifier = Modifier.size(20.dp),
                    tint = if (isActive) {
                        TvMaterialTheme.colorScheme.primary
                    } else {
                        TvMaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                TvText(
                    text = title,
                    style = TvMaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TvText(
                    text = summary,
                    style = TvMaterialTheme.typography.bodySmall,
                    color = TvMaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            TvStatusTag(
                label = stringResource(if (isActive) R.string.tv_state_on else R.string.tv_state_off),
                accent = isActive
            )
        }
    }
}

@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.tv.material3.ExperimentalTvMaterial3Api::class
)

package moe.shizuku.manager.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text as TvText
import androidx.wear.compose.material3.AlertDialog as WearAlertDialog
import androidx.wear.compose.material3.Button as WearButton
import androidx.wear.compose.material3.FilledTonalButton as WearFilledTonalButton
import androidx.wear.compose.material3.MaterialTheme as WearMaterialTheme
import androidx.wear.compose.material3.Text as WearText
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.MonospaceLog
import moe.shizuku.manager.ui.compose.ShizukuIcon
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvDialog
import moe.shizuku.manager.ui.compose.TvSecondaryButton
import moe.shizuku.manager.utils.EnvironmentUtils

@Composable
fun HomeErrorDialog(message: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val isWatch = EnvironmentUtils.isWatch(context)
    val isTv = EnvironmentUtils.isTV(context)

    if (isWatch) {
        moe.shizuku.manager.ui.compose.WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                title = { WearText(stringResource(R.string.starter)) },
                text = { WearText(message) }
            ) {
                item {
                    WearButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(android.R.string.ok))
                    }
                }
            }
        }
    } else if (isTv) {
        val primaryFocusRequester = remember { FocusRequester() }
        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
            TvDialog(
                onDismissRequest = onDismiss,
                title = { TvText(stringResource(R.string.starter)) },
                text = { TvText(message) },
                initialFocusRequester = primaryFocusRequester,
                confirmButton = {
                    TvActionButton(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(primaryFocusRequester)
                    ) {
                        TvText(stringResource(android.R.string.ok))
                    }
                }
            )
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.starter)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}


@Composable
fun SmartLogRecoveryDialog(
    logText: String,
    snapshotCount: Int,
    totalErrorEvents: Int,
    isMultiError: Boolean,
    onCopy: () -> Unit,
    onClear: () -> Unit,
    onOpenIssues: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val isWatch = EnvironmentUtils.isWatch(context)
    val isTv = EnvironmentUtils.isTV(context)
    val headerMessage = if (isMultiError) {
        stringResource(R.string.smart_log_dialog_message_multiple, totalErrorEvents.coerceAtLeast(2))
    } else {
        stringResource(R.string.smart_log_dialog_message_single)
    }
    val logScrollState = rememberScrollState()

    if (isWatch) {
        moe.shizuku.manager.ui.compose.WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                title = { WearText(stringResource(R.string.smart_log_dialog_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        WearText(
                            text = headerMessage,
                            style = WearMaterialTheme.typography.bodySmall
                        )
                        WearText(
                            text = logText.take(600),
                            style = WearMaterialTheme.typography.bodySmall
                        )
                    }
                }
            ) {
                item {
                    WearButton(onClick = onCopy, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(R.string.smart_log_button_copy))
                    }
                }
                item {
                    WearFilledTonalButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(R.string.smart_log_button_close))
                    }
                }
                item {
                    WearButton(onClick = onOpenIssues, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(R.string.smart_log_button_open_issues))
                    }
                }
            }
        }
    } else if (isTv) {
        val primaryFocusRequester = remember { FocusRequester() }
        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
            TvDialog(
                onDismissRequest = onDismiss,
                title = { TvText(stringResource(R.string.smart_log_dialog_title)) },
                initialFocusRequester = primaryFocusRequester,
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TvText(headerMessage)
                        MonospaceLog(logText)
                        TvSecondaryButton(
                            onClick = onOpenIssues,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            TvText(stringResource(R.string.smart_log_button_open_issues))
                        }
                    }
                },
                confirmButton = {
                    TvActionButton(
                        onClick = onCopy,
                        modifier = Modifier.focusRequester(primaryFocusRequester)
                    ) {
                        TvText(stringResource(R.string.smart_log_button_copy))
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (snapshotCount > 0) {
                            TvSecondaryButton(onClick = onClear) {
                                TvText(stringResource(R.string.smart_log_button_clear))
                            }
                        }
                        TvSecondaryButton(onClick = onDismiss) {
                            TvText(stringResource(R.string.smart_log_button_close))
                        }
                    }
                }
            )
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text(
                    text = stringResource(R.string.smart_log_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = if (snapshotCount > 0) {
                                    stringResource(R.string.smart_log_window_header, snapshotCount)
                                } else {
                                    stringResource(R.string.smart_log_window_header_clean)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 2.dp),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )

                            SelectionContainer {
                                Text(
                                    text = logText,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 120.dp, max = 240.dp)
                                        .verticalScroll(logScrollState)
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(
                            onClick = onCopy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.smart_log_button_copy),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = stringResource(R.string.smart_log_button_close),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    if (snapshotCount > 0) {
                        OutlinedButton(
                            onClick = onClear,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.smart_log_button_clear))
                        }
                    }

                    Button(
                        onClick = onOpenIssues,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.large
                    ) {
                        ShizukuIcon(
                            icon = R.drawable.ic_outline_open_in_new_24,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.smart_log_button_open_issues),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = null
        )
    }
}

@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.tv.material3.ExperimentalTvMaterial3Api::class
)

package moe.shizuku.manager.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text as TvText
import androidx.wear.compose.material3.AlertDialog as WearAlertDialog
import androidx.wear.compose.material3.Button as WearButton
import androidx.wear.compose.material3.FilledTonalButton as WearFilledTonalButton
import androidx.wear.compose.material3.Text as WearText
import moe.shizuku.manager.R
import moe.shizuku.manager.ui.compose.TvActionButton
import moe.shizuku.manager.ui.compose.TvDialog
import moe.shizuku.manager.ui.compose.TvSecondaryButton
import moe.shizuku.manager.utils.EnvironmentUtils

@Composable
fun HomeStopDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val context = LocalContext.current
    val isWatch = EnvironmentUtils.isWatch(context)
    val isTv = EnvironmentUtils.isTV(context)

    if (isWatch) {
        moe.shizuku.manager.ui.compose.WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                title = { WearText(stringResource(R.string.action_stop)) },
                text = { WearText(stringResource(R.string.dialog_stop_message)) }
            ) {
                item {
                    WearButton(onClick = { onConfirm(); onDismiss() }, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(android.R.string.ok))
                    }
                }
                item {
                    WearFilledTonalButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(android.R.string.cancel))
                    }
                }
            }
        }
    } else if (isTv) {
        val primaryFocusRequester = remember { FocusRequester() }
        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
            TvDialog(
                onDismissRequest = onDismiss,
                title = { TvText(stringResource(R.string.action_stop)) },
                text = { TvText(stringResource(R.string.dialog_stop_message)) },
                initialFocusRequester = primaryFocusRequester,
                confirmButton = {
                    TvActionButton(
                        onClick = { onConfirm(); onDismiss() },
                        modifier = Modifier.focusRequester(primaryFocusRequester)
                    ) {
                        TvText(stringResource(android.R.string.ok))
                    }
                },
                dismissButton = {
                    TvSecondaryButton(onClick = onDismiss) {
                        TvText(stringResource(android.R.string.cancel))
                    }
                }
            )
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.action_stop)) },
            text = { Text(stringResource(R.string.dialog_stop_message)) },
            confirmButton = {
                TextButton(onClick = { onConfirm(); onDismiss() }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
fun HomeStartMethodDialog(
    onDismiss: () -> Unit,
    onRoot: () -> Unit,
    onAdb: () -> Unit
) {
    val context = LocalContext.current
    val isWatch = EnvironmentUtils.isWatch(context)
    val isTv = EnvironmentUtils.isTV(context)
    val title = stringResource(R.string.home_start_method_title)
    val message = stringResource(R.string.home_start_method_message)
    val rootLabel = stringResource(R.string.home_start_method_root)
    val adbLabel = stringResource(R.string.home_start_method_adb)

    if (isWatch) {
        moe.shizuku.manager.ui.compose.WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                title = { WearText(title) }
            ) {
                item {
                    WearButton(onClick = onRoot, modifier = Modifier.fillMaxWidth()) {
                        WearText(rootLabel)
                    }
                }
                item {
                    WearFilledTonalButton(onClick = onAdb, modifier = Modifier.fillMaxWidth()) {
                        WearText(adbLabel)
                    }
                }
                item {
                    WearFilledTonalButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(android.R.string.cancel))
                    }
                }
            }
        }
    } else if (isTv) {
        val primaryFocusRequester = remember { FocusRequester() }
        moe.shizuku.manager.ui.compose.TvShizukuTheme(wrapSurface = false) {
            TvDialog(
                onDismissRequest = onDismiss,
                title = { TvText(title) },
                text = { TvText(message) },
                initialFocusRequester = primaryFocusRequester,
                confirmButton = {
                    TvActionButton(
                        onClick = onRoot,
                        modifier = Modifier.focusRequester(primaryFocusRequester)
                    ) {
                        TvText(rootLabel)
                    }
                },
                dismissButton = {
                    TvSecondaryButton(onClick = onAdb) {
                        TvText(adbLabel)
                    }
                }
            )
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onRoot, modifier = Modifier.fillMaxWidth()) {
                        Text(rootLabel)
                    }
                    FilledTonalButton(onClick = onAdb, modifier = Modifier.fillMaxWidth()) {
                        Text(adbLabel)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.tv.material3.ExperimentalTvMaterial3Api::class
)

package moe.shizuku.manager.home

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
fun HomeAboutDialog(
    onDismiss: () -> Unit,
    onSourceCode: () -> Unit
) {
    val context = LocalContext.current
    val isWatch = EnvironmentUtils.isWatch(context)
    val isTv = EnvironmentUtils.isTV(context)
    val versionName = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }

    if (isWatch) {
        moe.shizuku.manager.ui.compose.WearShizukuTheme {
            WearAlertDialog(
                visible = true,
                onDismissRequest = onDismiss,
                title = { WearText(stringResource(R.string.app_name)) },
                text = { WearText(versionName ?: "") }
            ) {
                item {
                    WearButton(onClick = onSourceCode, modifier = Modifier.fillMaxWidth()) {
                        WearText(stringResource(R.string.about_source_code_button))
                    }
                }
                item {
                    WearFilledTonalButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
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
                title = { TvText(stringResource(R.string.app_name)) },
                text = { TvText(versionName ?: "") },
                initialFocusRequester = primaryFocusRequester,
                confirmButton = {
                    TvActionButton(
                        onClick = onSourceCode,
                        modifier = Modifier.focusRequester(primaryFocusRequester)
                    ) {
                        TvText(stringResource(R.string.about_source_code_button))
                    }
                },
                dismissButton = {
                    TvSecondaryButton(onClick = onDismiss) {
                        TvText(stringResource(android.R.string.ok))
                    }
                }
            )
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.app_name)) },
            text = { Text(versionName ?: "") },
            confirmButton = {
                TextButton(onClick = onSourceCode) {
                    Text(stringResource(R.string.about_source_code_button))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}
